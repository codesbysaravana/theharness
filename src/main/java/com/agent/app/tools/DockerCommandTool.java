package com.agent.app.tools;

import com.agent.app.config.Config;
import com.agent.app.tools.SandboxExecutor.CancelControl;
import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/**
 * The {@code run_command} tool: delegates shell execution to a {@link SandboxExecutor} mounted onto
 * the run's durable workspace directory.
 */
public final class DockerCommandTool {

    public static final String TOOL_NAME = "run_command";
    public static final String DEFAULT_IMAGE = SandboxSpec.DEFAULT_IMAGE;

    private static final Duration DEFAULT_TIMEOUT = Config.getSandboxCommandTimeout();

    private DockerCommandTool() {}

    public static Tool create() {
        SandboxSpec spec = SandboxSpec.fromConfig();
        WorkspaceManager workspaces = new WorkspaceManager(spec.workspaceRoot());
        SandboxExecutor executor = new DockerSandboxExecutor(
                spec,
                DockerSandboxExecutor::runProcess,
                Config.getSandboxIdleTtl(),
                Clock.systemUTC(),
                false
        );
        return create(spec, executor, workspaces, DEFAULT_TIMEOUT);
    }

    public static Tool create(SandboxExecutor executor, WorkspaceManager workspaces) {
        SandboxSpec spec = (executor instanceof DockerSandboxExecutor dockerExecutor)
                ? dockerExecutor.spec()
                : SandboxSpec.fromConfig();
        return create(spec, executor, workspaces, DEFAULT_TIMEOUT);
    }

    static Tool create(SandboxSpec spec, SandboxExecutor executor, WorkspaceManager workspaces, Duration timeout) {
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(executor, "executor must not be null");
        Objects.requireNonNull(workspaces, "workspaces must not be null");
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
                        workspace = (ctx != null && ctx.workspace() != null)
                                ? ctx.workspace()
                                : workspaces.ensureWorkspace(runId);
                        WorkspaceManager.validateRunId(runId);
                    } catch (Exception e) {
                        return "Error: " + e.getMessage();
                    }

                    try {
                        CancelControl cancelControl = ctx == null ? CancelControl.NONE : new CancelControl() {
                            @Override
                            public boolean isCancelled() {
                                return ctx.isCancelled().getAsBoolean();
                            }

                            @Override
                            public void onCancel(Runnable hook) {
                                ctx.onCancelHook().accept(hook);
                            }
                        };
                        ExecutionResult result = executor.execute(
                                runId,
                                workspace,
                                shellCommand,
                                timeout,
                                ctx != null ? ctx.onOutputChunk() : chunk -> {},
                                cancelControl,
                                ctx != null ? ctx.onSandboxReady() : containerRef -> {},
                                ctx != null ? ctx.onSlotWait() : ms -> {}
                        );
                        if (result.cancelled()) {
                            return formatResult("Command cancelled", result.output());
                        }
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
                },
                DockerCommandTool::isFailure
        );
    }

    /**
     * Anything that is not a clean exit is a failure: a non-zero code, a timeout, a cancel, or a command
     * the tool refused to run. The header {@link #formatResult} writes is the whole test.
     */
    static boolean isFailure(String output) {
        return output == null || !output.startsWith("exit_code: 0");
    }

    private static String describe(SandboxSpec spec) {
        String network = spec.networkEnabled()
                ? "The container has network access (" + spec.network() + ")."
                : "The container has no network access, so package installs fail until the harness sets "
                        + "SANDBOX_NETWORK=bridge.";
        return "Runs a shell command with `sh -c` inside an ephemeral sandbox container mounted on "
                + SandboxSpec.WORKSPACE_MOUNT + " and returns its exit code and output. Prefer read_file, "
                + "write_file, and edit_file for reading or editing files; use run_command for tests, builds, "
                + "and shell tasks. The container uses " + spec.image() + " (" + spec.memory() + " RAM, "
                + spec.cpus() + " CPU(s), " + spec.pidsLimit() + " processes, all Linux capabilities dropped) "
                + "and is stopped when idle, while " + SandboxSpec.WORKSPACE_MOUNT + " persists on the host "
                + "volume. " + network;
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
}
