package com.agent.app.workspace;

import com.agent.app.config.Config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Comparator;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Owns durable workspace directories on the host volume.
 *
 * A workspace belongs to a conversation ({@code conversations/<conversationId>}), so the second turn
 * of a conversation finds the files the first turn made. Directories made before conversations
 * existed are {@code <runId>} and are moved by {@code ConversationMigration}.
 *
 * Workspaces survive container eviction and harness restarts; every path read or written by host
 * tools is confined to the conversation's workspace root after symlink resolution.
 */
public final class WorkspaceManager {

    public static final String CONTAINER_WORKSPACE_MOUNT = "/workspace";
    /** Directory under the workspace root that holds one directory per conversation. */
    public static final String CONVERSATIONS_DIR = "conversations";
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

    /** The directory that holds one workspace per conversation. */
    public Path conversationRoot() {
        return workspaceRoot.resolve(CONVERSATIONS_DIR);
    }

    public Path workspaceForConversation(String conversationId) {
        String validId = validateRunId(conversationId);
        Path dir = conversationRoot().resolve(validId).normalize();
        if (!dir.startsWith(workspaceRoot)) {
            throw new IllegalArgumentException("conversationId escapes the workspace root: " + conversationId);
        }
        return dir;
    }

    public Path ensureWorkspace(String runId) {
        Path dir = workspaceFor(runId);
        return prepareDirectory(dir, runId);
    }

    public Path ensureConversationWorkspace(String conversationId) {
        Path dir = workspaceForConversation(conversationId);
        return prepareDirectory(dir, conversationId);
    }

    private Path prepareDirectory(Path dir, String ownerId) {
        try {
            Files.createDirectories(workspaceRoot);
            Files.createDirectories(dir);
            // The sandbox container runs as uid 1000 while the harness may run as root, so a
            // root-owned 0755 workspace is not writable from inside the container.
            try {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxrwxrwx"));
            } catch (UnsupportedOperationException notPosix) {
                // Filesystem without POSIX permissions: nothing to widen.
            }
            Path realRoot = workspaceRoot.toRealPath();
            Path realDir = dir.toRealPath();
            if (!realDir.startsWith(realRoot)) {
                throw new IllegalArgumentException("Workspace symlink escapes root: " + ownerId);
            }
            return realDir;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to prepare workspace for " + ownerId, e);
        }
    }

    /**
     * Resolves {@code rawPath} strictly inside a conversation's workspace. Accepts workspace-relative
     * paths or {@code /workspace/...} paths; rejects other absolute paths, traversal, and symlinks
     * pointing outside the workspace.
     */
    public Path resolveConversationPath(String conversationId, String rawPath) {
        return resolveInDirectory(ensureConversationWorkspace(conversationId), rawPath);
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

    /**
     * Deletes expired workspace directories that no active conversation or run is using. Run history
     * in {@code runs/} is kept untouched, and the {@code conversations} directory itself is never a
     * candidate.
     */
    public int pruneExpired(Set<String> activeIds, long nowMillis, Duration retention) {
        Objects.requireNonNull(retention, "retention must not be null");
        if (!Files.isDirectory(workspaceRoot)) {
            return 0;
        }
        Set<String> active = activeIds == null ? Set.of() : activeIds;
        long cutoffMillis = nowMillis - retention.toMillis();
        int pruned = 0;

        pruned += pruneDirectoriesUnder(workspaceRoot, active, cutoffMillis, CONVERSATIONS_DIR);
        Path conversations = conversationRoot();
        if (Files.isDirectory(conversations)) {
            pruned += pruneDirectoriesUnder(conversations, active, cutoffMillis, null);
        }
        return pruned;
    }

    private static int pruneDirectoriesUnder(Path parent, Set<String> active, long cutoffMillis, String skipName) {
        int pruned = 0;
        try (Stream<Path> dirs = Files.list(parent)) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                String name = dir.getFileName().toString();
                if (skipName != null && skipName.equals(name)) {
                    continue;
                }
                if (active.contains(name)) {
                    continue;
                }
                if (latestModifiedMillis(dir) <= cutoffMillis) {
                    deleteRecursively(dir);
                    // The snapshot marker lives beside the directory, so it goes with it.
                    try {
                        Files.deleteIfExists(WorkspaceSnapshotArchiver.markerFor(dir));
                    } catch (IOException e) {
                        System.err.println("Could not delete the snapshot marker for " + dir + ": " + e.getMessage());
                    }
                    pruned++;
                }
            }
        } catch (IOException e) {
            System.err.println("Could not prune expired workspaces under " + parent + ": " + e.getMessage());
        }
        return pruned;
    }

    private static long latestModifiedMillis(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            long latest = 0L;
            for (Path path : (Iterable<Path>) walk::iterator) {
                try {
                    long mtime = Files.getLastModifiedTime(path).toMillis();
                    if (mtime > latest) {
                        latest = mtime;
                    }
                } catch (IOException ignored) {
                }
            }
            return latest;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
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
