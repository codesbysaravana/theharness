package com.agent.app.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The {@code run_command} tool: one long-lived container per run, plus a workspace directory on the
 * host that outlives it.
 *
 * The container is disposable and the workspace is not. Files written under {@link SandboxSpec#WORKSPACE_MOUNT}
 * land in a host directory keyed by run id, so a container that dies, or a harness that restarts,
 * comes back to the same files. Everything outside that mount is gone when the container is.
 */
public final class DockerCommandTool {

    public static final String TOOL_NAME = "run_command";
    public static final String DEFAULT_IMAGE = SandboxSpec.DEFAULT_IMAGE;

    /** Label that marks a container as ours, so the startup sweep never touches anyone else's. */
    static final String APP_LABEL = "app=theharness";

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    /** Creating a container may have to pull the image first, so it gets its own, longer budget. */
    private static final Duration SETUP_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration REAP_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_OUTPUT_BYTES = 16_384;

    @FunctionalInterface
    interface CommandExecutor {
        ExecutionResult execute(List<String> command, Duration timeout) throws IOException, InterruptedException;
    }

    record ExecutionResult(int exitCode, String output, boolean timedOut) {}

    private DockerCommandTool() {}

    public static Tool create() {
        return create(SandboxSpec.fromConfig(), DockerCommandTool::runProcess, DEFAULT_TIMEOUT);
    }

    public static Tool create(String image) {
        return create(SandboxSpec.defaults().withImage(image), DockerCommandTool::runProcess, DEFAULT_TIMEOUT);
    }

    static Tool create(SandboxSpec spec, CommandExecutor executor, Duration timeout) {
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(executor, "executor must not be null");
        Objects.requireNonNull(timeout, "timeout must not be null");

        return new Tool(
                TOOL_NAME,
                describe(spec),
                buildParametersSchema(),
                (ctx, args) -> {
                    String shellCommand = args.path("command").asText("");
                    if (shellCommand.isBlank()) {
                        return "Error: 'command' must not be blank";
                    }

                    String runId = (ctx != null && ctx.runId() != null && !ctx.runId().isBlank())
                            ? ctx.runId()
                            : "unknown";

                    Path workspace;
                    try {
                        workspace = prepareWorkspace(spec, runId);
                    } catch (Exception e) {
                        return "Error: " + e.getMessage();
                    }

                    try {
                        String containerId = ensureContainer(ctx, runId, spec, workspace, executor);
                        List<String> execCmd = List.of(
                                "docker", "exec", containerId, "sh", "-c", shellCommand
                        );
                        ExecutionResult result = executor.execute(execCmd, timeout);
                        if (result.timedOut()) {
                            return formatResult("Command timed out after " + timeout.toSeconds() + "s", result.output());
                        }
                        return formatResult("exit_code: " + result.exitCode(), result.output());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return "Error: command execution interrupted";
                    } catch (Exception e) {
                        return "Error executing docker command: " + e.getMessage();
                    }
                }
        );
    }

    private static String describe(SandboxSpec spec) {
        String network = spec.networkEnabled()
                ? "The container has network access (" + spec.network() + ")."
                : "The container has no network access, so package installs fail until the harness sets "
                        + "SANDBOX_NETWORK=bridge.";
        return "Runs a shell command with `sh -c` inside the sandbox container for this run and returns its exit code "
                + "and output. The container is built from " + spec.image() + " and limited to " + spec.memory()
                + " of memory, " + spec.cpus() + " CPU(s) and " + spec.pidsLimit() + " processes, with all Linux "
                + "capabilities dropped and no privilege escalation. Only " + SandboxSpec.WORKSPACE_MOUNT
                + " survives: it is a host directory bind-mounted into the container and reused when the run resumes. "
                + "Everything else in the container filesystem is thrown away. " + network;
    }

    private static Path prepareWorkspace(SandboxSpec spec, String runId) throws IOException {
        Path workspace = spec.workspaceFor(runId);
        Files.createDirectories(workspace);
        return workspace;
    }

    private static String ensureContainer(
            Tool.Context ctx,
            String runId,
            SandboxSpec spec,
            Path workspace,
            CommandExecutor executor
    ) throws IOException, InterruptedException {
        String recorded = ctx != null ? ctx.containerId() : null;
        if (recorded != null && !recorded.isBlank()) {
            String adopted = adopt(recorded, ctx, executor);
            if (adopted != null) {
                return adopted;
            }
        }

        // The run record lost its container id (or the container is gone). The container may still be
        // there under its deterministic name, so adopt that instead of starting a second sandbox for
        // the same run and splitting the work across two filesystems.
        String byName = adopt(spec.containerName(runId), ctx, executor);
        if (byName != null) {
            return byName;
        }

        ExecutionResult created = executor.execute(createCommand(runId, spec, workspace), SETUP_TIMEOUT);
        if (created.timedOut() || created.exitCode() != 0) {
            throw new IOException("Failed to start sandbox container: " + created.output());
        }
        String newContainerId = created.output() != null ? created.output().trim() : "";
        if (newContainerId.isBlank()) {
            throw new IOException("Docker returned an empty container id");
        }
        remember(ctx, newContainerId);
        return newContainerId;
    }

    /**
     * Binds to an existing container, waking it if it is stopped.
     *
     * @return the container reference, or {@code null} when there is nothing to bind to
     */
    private static String adopt(String containerRef, Tool.Context ctx, CommandExecutor executor)
            throws IOException, InterruptedException {
        ExecutionResult inspect = executor.execute(
                List.of("docker", "inspect", "-f", "{{.State.Running}}", containerRef),
                SETUP_TIMEOUT
        );
        if (inspect.timedOut() || inspect.exitCode() != 0) {
            return null;
        }

        String running = inspect.output() != null ? inspect.output().trim() : "";
        if ("true".equalsIgnoreCase(running)) {
            remember(ctx, containerRef);
            return containerRef;
        }

        ExecutionResult started = executor.execute(List.of("docker", "start", containerRef), SETUP_TIMEOUT);
        if (started.exitCode() == 0 && !started.timedOut()) {
            remember(ctx, containerRef);
            return containerRef;
        }
        throw new IOException("Failed to wake stopped container " + containerRef + ": " + started.output());
    }

    private static void remember(Tool.Context ctx, String containerRef) {
        if (ctx == null || ctx.onContainerId() == null) {
            return;
        }
        if (containerRef.equals(ctx.containerId())) {
            return;
        }
        ctx.onContainerId().accept(containerRef);
    }

    private static List<String> createCommand(String runId, SandboxSpec spec, Path workspace) {
        List<String> command = new ArrayList<>(List.of(
                "docker", "run", "-d",
                "--name", spec.containerName(runId),
                "--label", APP_LABEL,
                "--label", "run_id=" + runId,
                "--init",
                "--memory", spec.memory(),
                "--memory-swap", spec.memory(),
                "--cpus", spec.cpus(),
                "--pids-limit", String.valueOf(spec.pidsLimit()),
                "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges",
                "--network", spec.network(),
                "--mount", "type=bind,source=" + workspace + ",target=" + SandboxSpec.WORKSPACE_MOUNT,
                "--workdir", SandboxSpec.WORKSPACE_MOUNT,
                spec.image(),
                "sleep", "infinity"
        ));
        return List.copyOf(command);
    }

    /** Removes a sandbox container, ignoring every failure: the run is already over by this point. */
    public static void removeContainerQuietly(String containerRef) {
        removeContainer(containerRef, DockerCommandTool::runProcess);
    }

    static boolean removeContainer(String containerRef, CommandExecutor executor) {
        if (containerRef == null || containerRef.isBlank()) {
            return false;
        }
        try {
            ExecutionResult removed = executor.execute(
                    List.of("docker", "rm", "-f", containerRef),
                    REAP_TIMEOUT
            );
            if (removed.timedOut() || removed.exitCode() != 0) {
                System.err.println("Could not remove sandbox container " + containerRef + ": "
                        + oneLine(removed.output()));
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            System.err.println("Could not remove sandbox container " + containerRef + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Removes sandbox containers left behind by a harness that died before it could reap them.
     *
     * A container is kept when its run id is still live (in progress or running); the run will adopt
     * it by name when it resumes. Everything else we labelled is removed.
     *
     * @return how many containers were removed
     */
    public static int sweepOrphans(Set<String> liveRunIds) {
        return sweepOrphans(liveRunIds, DockerCommandTool::runProcess);
    }

    static int sweepOrphans(Set<String> liveRunIds, CommandExecutor executor) {
        Set<String> live = liveRunIds == null ? Set.of() : liveRunIds;
        List<String> orphanRefs = new ArrayList<>();

        try {
            ExecutionResult listed = executor.execute(
                    List.of(
                            "docker", "ps", "-a",
                            "--filter", "label=" + APP_LABEL,
                            "--format", "{{.ID}} {{.Label \"run_id\"}}"
                    ),
                    REAP_TIMEOUT
            );
            if (listed.timedOut() || listed.exitCode() != 0) {
                System.err.println("Could not list sandbox containers: " + oneLine(listed.output()));
                return 0;
            }
            String output = listed.output() != null ? listed.output() : "";
            for (String line : output.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int space = trimmed.indexOf(' ');
                String containerId = space < 0 ? trimmed : trimmed.substring(0, space);
                String runId = space < 0 ? "" : trimmed.substring(space + 1).trim();
                if (!live.contains(runId)) {
                    orphanRefs.add(containerId);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception e) {
            System.err.println("Could not list sandbox containers: " + e.getMessage());
            return 0;
        }

        int removed = 0;
        for (String ref : orphanRefs) {
            if (removeContainer(ref, executor)) {
                removed++;
            }
        }
        return removed;
    }

    private static String oneLine(String output) {
        if (output == null) {
            return "";
        }
        return output.trim().replaceAll("\\s+", " ");
    }

    private static ObjectNode buildParametersSchema() {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode props = schema.putObject("properties");
        ObjectNode commandProp = props.putObject("command");
        commandProp.put("type", "string");
        commandProp.put("description", "Shell command to run inside the sandbox container via sh -c.");

        ArrayNode required = schema.putArray("required");
        required.add("command");
        schema.put("additionalProperties", false);
        return schema;
    }

    private static String formatResult(String header, String output) {
        if (output == null || output.isEmpty()) {
            return header;
        }
        return header + "\n" + output;
    }

    private static ExecutionResult runProcess(List<String> command, Duration timeout)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();

        CompletableFuture<String> outputFuture = CompletableFuture.supplyAsync(() -> {
            try (InputStream in = process.getInputStream()) {
                return readBounded(in, MAX_OUTPUT_BYTES);
            } catch (IOException e) {
                return "";
            }
        });

        boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            return new ExecutionResult(-1, safeJoin(outputFuture), true);
        }

        return new ExecutionResult(process.exitValue(), safeJoin(outputFuture), false);
    }

    private static String readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        boolean truncated = false;
        int read;
        while ((read = in.read(chunk)) != -1) {
            int remaining = maxBytes - buffer.size();
            if (remaining > 0) {
                int toWrite = Math.min(read, remaining);
                buffer.write(chunk, 0, toWrite);
                if (toWrite < read) {
                    truncated = true;
                }
            } else {
                truncated = true;
            }
        }
        String text = buffer.toString(StandardCharsets.UTF_8);
        return truncated ? text + "\n...[truncated]" : text;
    }

    private static String safeJoin(CompletableFuture<String> future) {
        try {
            return future.get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "";
        }
    }
}
