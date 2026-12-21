package com.agent.app.tools;

import com.agent.app.config.Config;
import com.agent.app.tools.SandboxExecutor.CancelControl;
import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * The {@code run_command} tool: delegates shell execution to a {@link SandboxExecutor} mounted onto
 * the run's durable workspace directory.
 */
public final class DockerCommandTool {

    public static final String TOOL_NAME = "run_command";

    private static final Duration DEFAULT_TIMEOUT = Config.getSandboxCommandTimeout();

    private DockerCommandTool() {}

    /**
     * The spec is passed in rather than read back off the executor: a tool that asks what kind of
     * executor it was given is a tool that only works with one of them, which is the opposite of what
     * {@link SandboxExecutor} is for.
     */
    public static Tool create(SandboxSpec spec, SandboxExecutor executor, WorkspaceManager workspaces) {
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

                    Tool.Execution execution = ctx == null ? Tool.Execution.NONE : ctx.execution();
                    try {
                        CancelControl cancelControl = ctx == null ? CancelControl.NONE : new CancelControl() {
                            @Override
                            public boolean isCancelled() {
                                return execution.isCancelled().getAsBoolean();
                            }

                            @Override
                            public void onCancel(Runnable hook) {
                                execution.onCancelHook().accept(hook);
                            }
                        };
                        ExecutionResult result = executor.execute(new SandboxExecutor.Request(
                                runId,
                                workspace,
                                shellCommand,
                                timeout,
                                execution.onOutputChunk(),
                                cancelControl,
                                execution.onSandboxReady(),
                                execution.onSlotWait(),
                                execution.onSandboxPhases()
                        ));
                        if (result.cancelled()) {
                            return formatResult("Command cancelled", result.output());
                        }
                        if (result.timedOut()) {
                            return formatResult("Command timed out after " + timeout.toSeconds() + "s", result.output());
                        }
                        return formatResult(describeExit(result.exitCode()), result.output());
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
     * An exit code that means something other than "your command returned this".
     *
     * <p>137 is what a kernel sends when it kills a process for using too much memory, and it is also
     * what a container gets when it is stopped from outside: a bare number there reads like a bug in
     * the command, and the fix is somewhere else entirely. Naming it saves the model, and whoever
     * reads the trace, from guessing.
     */
    static String describeExit(int exitCode) {
        return switch (exitCode) {
            case 137 -> "exit_code: 137 (SIGKILL: the sandbox ran out of memory or the container was stopped)";
            case 143 -> "exit_code: 143 (SIGTERM: the command was asked to stop)";
            case 139 -> "exit_code: 139 (SIGSEGV: the command crashed the process)";
            default -> "exit_code: " + exitCode;
        };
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
