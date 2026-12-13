package com.agent.app.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class DockerCommandTool {

    public static final String TOOL_NAME = "run_command";
    public static final String DEFAULT_IMAGE = "alpine:latest";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_OUTPUT_BYTES = 16_384;

    @FunctionalInterface
    interface CommandExecutor {
        ExecutionResult execute(List<String> command, Duration timeout) throws IOException, InterruptedException;
    }

    record ExecutionResult(int exitCode, String output, boolean timedOut) {}

    private DockerCommandTool() {}

    public static Tool create() {
        return create(DEFAULT_IMAGE);
    }

    public static Tool create(String image) {
        return create(image, DockerCommandTool::runProcess, DEFAULT_TIMEOUT);
    }

    static Tool create(String image, CommandExecutor executor, Duration timeout) {
        Objects.requireNonNull(image, "image must not be null");
        Objects.requireNonNull(executor, "executor must not be null");
        Objects.requireNonNull(timeout, "timeout must not be null");

        return new Tool(
                TOOL_NAME,
                "Executes a shell command inside a persistent " + image + " sandbox container labeled with the run id.",
                buildParametersSchema(),
                (ctx, args) -> {
                    String shellCommand = args.path("command").asText("");
                    if (shellCommand.isBlank()) {
                        return "Error: 'command' must not be blank";
                    }

                    String runId = (ctx != null && ctx.runId() != null && !ctx.runId().isBlank())
                            ? ctx.runId()
                            : "unknown";

                    try {
                        String containerId = ensureContainer(ctx, runId, image, executor, timeout);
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

    private static String ensureContainer(
            Tool.Context ctx,
            String runId,
            String image,
            CommandExecutor executor,
            Duration timeout
    ) throws IOException, InterruptedException {
        String existingId = ctx != null ? ctx.containerId() : null;
        if (existingId != null && !existingId.isBlank()) {
            ExecutionResult inspect = executor.execute(
                    List.of("docker", "inspect", "-f", "{{.State.Running}}", existingId),
                    timeout
            );
            if (inspect.exitCode() == 0 && !inspect.timedOut()) {
                String running = inspect.output() != null ? inspect.output().trim() : "";
                if ("true".equalsIgnoreCase(running)) {
                    return existingId;
                }
                ExecutionResult started = executor.execute(List.of("docker", "start", existingId), timeout);
                if (started.exitCode() == 0 && !started.timedOut()) {
                    return existingId;
                }
                throw new IOException("Failed to wake stopped container " + existingId + ": " + started.output());
            }
        }

        ExecutionResult created = executor.execute(
                List.of(
                        "docker", "run", "-d",
                        "--label", "run_id=" + runId,
                        image,
                        "sleep", "infinity"
                ),
                timeout
        );
        if (created.timedOut() || created.exitCode() != 0) {
            throw new IOException("Failed to start sandbox container: " + created.output());
        }
        String newContainerId = created.output() != null ? created.output().trim() : "";
        if (newContainerId.isBlank()) {
            throw new IOException("Docker returned an empty container id");
        }
        if (ctx != null && ctx.onContainerId() != null) {
            ctx.onContainerId().accept(newContainerId);
        }
        return newContainerId;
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
