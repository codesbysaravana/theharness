package com.agent.app.workspace;

import com.agent.app.config.Config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Owns durable run workspace directories on the host volume ({@code workspaces/<runId>}).
 *
 * Workspaces survive container eviction and harness restarts; every path read or written by host
 * tools is confined to the run's workspace root after symlink resolution.
 */
public final class WorkspaceManager {

    public static final String CONTAINER_WORKSPACE_MOUNT = "/workspace";
    private static final Pattern SAFE_RUN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");

    private final Path workspaceRoot;

    public WorkspaceManager() {
        this(Config.getSandboxWorkspaceDir());
    }

    public WorkspaceManager(Path workspaceRoot) {
        this.workspaceRoot = Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null")
                .toAbsolutePath()
                .normalize();
    }

    public Path root() {
        return workspaceRoot;
    }

    public static String validateRunId(String runId) {
        if (runId == null || !SAFE_RUN_ID.matcher(runId).matches()) {
            throw new IllegalArgumentException("Invalid runId for a workspace path: " + runId);
        }
        return runId;
    }

    public Path workspaceFor(String runId) {
        String validRunId = validateRunId(runId);
        Path dir = workspaceRoot.resolve(validRunId).normalize();
        if (!dir.startsWith(workspaceRoot)) {
            throw new IllegalArgumentException("runId escapes the workspace root: " + runId);
        }
        return dir;
    }

    public Path ensureWorkspace(String runId) {
        Path dir = workspaceFor(runId);
        try {
            Files.createDirectories(workspaceRoot);
            Files.createDirectories(dir);
            Path realRoot = workspaceRoot.toRealPath();
            Path realDir = dir.toRealPath();
            if (!realDir.startsWith(realRoot)) {
                throw new IllegalArgumentException("Workspace symlink escapes root: " + runId);
            }
            return realDir;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to prepare workspace for " + runId, e);
        }
    }

    /**
     * Resolves {@code rawPath} strictly inside {@code runId}'s workspace. Accepts workspace-relative
     * paths or {@code /workspace/...} paths; rejects other absolute paths, traversal, and symlinks
     * pointing outside the workspace.
     */
    public Path resolvePath(String runId, String rawPath) {
        return resolveInDirectory(ensureWorkspace(runId), rawPath);
    }

    /**
     * Resolves {@code rawPath} strictly inside an already-known {@code workspaceDir}.
     */
    public Path resolveInDirectory(Path workspaceDir, String rawPath) {
        Objects.requireNonNull(workspaceDir, "workspaceDir must not be null");
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }
        String normalizedInput = normalizeContainerPrefix(rawPath.trim());
        Path relative;
        try {
            relative = Path.of(normalizedInput);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid path: " + rawPath);
        }

        if (relative.isAbsolute() || normalizedInput.startsWith("/") || normalizedInput.startsWith("\\")) {
            throw new IllegalArgumentException("Absolute path outside workspace is not allowed: " + rawPath);
        }

        Path realWorkspace;
        try {
            Files.createDirectories(workspaceDir);
            realWorkspace = workspaceDir.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to access workspace directory: " + workspaceDir, e);
        }

        Path candidate = realWorkspace.resolve(relative).normalize();
        if (!candidate.startsWith(realWorkspace)) {
            throw new IllegalArgumentException("Path escapes workspace: " + rawPath);
        }

        ensureNoSymlinkEscape(realWorkspace, candidate, rawPath);
        return candidate;
    }

    private static String normalizeContainerPrefix(String path) {
        String unixLike = path.replace('\\', '/');
        if (unixLike.equals(CONTAINER_WORKSPACE_MOUNT)) {
            return ".";
        }
        String prefix = CONTAINER_WORKSPACE_MOUNT + "/";
        if (unixLike.startsWith(prefix)) {
            return unixLike.substring(prefix.length());
        }
        return path;
    }

    private static void ensureNoSymlinkEscape(Path realWorkspace, Path candidate, String rawPath) {
        try {
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(candidate)) {
                    Path resolved = candidate.toRealPath();
                    if (!resolved.startsWith(realWorkspace)) {
                        throw new IllegalArgumentException("Symlink escapes workspace: " + rawPath);
                    }
                } else {
                    Path resolved = candidate.toRealPath();
                    if (!resolved.startsWith(realWorkspace)) {
                        throw new IllegalArgumentException("Path escapes workspace: " + rawPath);
                    }
                }
                return;
            }
            Path probe = candidate.getParent();
            while (probe != null && !Files.exists(probe)) {
                probe = probe.getParent();
            }
            if (probe != null && !probe.toRealPath().startsWith(realWorkspace)) {
                throw new IllegalArgumentException("Parent symlink escapes workspace: " + rawPath);
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot resolve path safely inside workspace: " + rawPath, e);
        }
    }
}
