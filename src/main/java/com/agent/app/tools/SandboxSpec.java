package com.agent.app.tools;

import com.agent.app.config.Config;

import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Everything a sandbox container is built from: which image, how much of the machine it may use,
 * whether it gets a network at all, and where its workspace lives on the host.
 *
 * Every field is validated here rather than at the docker command line, because these values come
 * from environment variables and end up as {@code docker run} arguments.
 */
public record SandboxSpec(
        String image,
        String network,
        String memory,
        String cpus,
        int pidsLimit,
        Path workspaceRoot
) {

    public static final String DEFAULT_IMAGE = "theharness-sandbox:latest";
    public static final String DEFAULT_NETWORK = "none";
    public static final String DEFAULT_MEMORY = "1g";
    public static final String DEFAULT_CPUS = "1.0";
    public static final int DEFAULT_PIDS_LIMIT = 256;
    public static final Path DEFAULT_WORKSPACE_ROOT = Path.of("workspaces");

    /** Where the host workspace directory shows up inside the container. */
    public static final String WORKSPACE_MOUNT = "/workspace";

    /** Prefix for the deterministic container name, so a restarted harness can find its container again. */
    static final String CONTAINER_PREFIX = "theharness-";

    private static final Pattern NO_WHITESPACE = Pattern.compile("\\S+");
    private static final Pattern SAFE_RUN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");

    public SandboxSpec {
        image = requireToken(image, "image");
        network = requireToken(network, "network");
        memory = requireToken(memory, "memory");
        cpus = requireToken(cpus, "cpus");
        if (pidsLimit < 1) {
            throw new IllegalArgumentException("pidsLimit must be at least 1");
        }
        workspaceRoot = Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null")
                .toAbsolutePath()
                .normalize();
    }

    public static SandboxSpec defaults() {
        return new SandboxSpec(
                DEFAULT_IMAGE,
                DEFAULT_NETWORK,
                DEFAULT_MEMORY,
                DEFAULT_CPUS,
                DEFAULT_PIDS_LIMIT,
                DEFAULT_WORKSPACE_ROOT
        );
    }

    public static SandboxSpec fromConfig() {
        return new SandboxSpec(
                Config.getSandboxImage(),
                Config.getSandboxNetwork(),
                Config.getSandboxMemory(),
                Config.getSandboxCpus(),
                Config.getSandboxPidsLimit(),
                Config.getSandboxWorkspaceDir()
        );
    }

    public SandboxSpec withImage(String newImage) {
        return new SandboxSpec(newImage, network, memory, cpus, pidsLimit, workspaceRoot);
    }

    public SandboxSpec withNetwork(String newNetwork) {
        return new SandboxSpec(image, newNetwork, memory, cpus, pidsLimit, workspaceRoot);
    }

    public SandboxSpec withWorkspaceRoot(Path newRoot) {
        return new SandboxSpec(image, network, memory, cpus, pidsLimit, newRoot);
    }

    public boolean networkEnabled() {
        return !"none".equalsIgnoreCase(network);
    }

    /** The host directory bind-mounted at {@link #WORKSPACE_MOUNT} for this run. */
    public Path workspaceFor(String runId) {
        if (runId == null || !SAFE_RUN_ID.matcher(runId).matches()) {
            throw new IllegalArgumentException("Invalid runId for a workspace path: " + runId);
        }
        Path dir = workspaceRoot.resolve(runId).normalize();
        if (!dir.startsWith(workspaceRoot)) {
            throw new IllegalArgumentException("runId escapes the workspace root: " + runId);
        }
        return dir;
    }

    public String containerName(String runId) {
        if (runId == null || !SAFE_RUN_ID.matcher(runId).matches()) {
            throw new IllegalArgumentException("Invalid runId for a container name: " + runId);
        }
        return CONTAINER_PREFIX + runId;
    }

    private static String requireToken(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        String trimmed = value.trim();
        if (!NO_WHITESPACE.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(field + " must not contain whitespace: " + value);
        }
        return trimmed;
    }
}
