package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.tools.DockerCommandTool.ExecutionResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DockerCommandToolTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static SandboxSpec spec(Path workspaceRoot) {
        return new SandboxSpec("theharness-sandbox:latest", "none", "1g", "1.0", 256, workspaceRoot);
    }

    @Test
    void createsContainerWithWorkspaceMountAndLimits(@TempDir Path workspaceRoot) {
        List<List<String>> commands = new ArrayList<>();
        AtomicReference<String> savedId = new AtomicReference<>();

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), (cmd, timeout) -> {
            commands.add(cmd);
            if ("inspect".equals(cmd.get(1))) {
                return new ExecutionResult(1, "Error: No such object: theharness-run-42", false);
            }
            if ("run".equals(cmd.get(1))) {
                return new ExecutionResult(0, "cid-123\n", false);
            }
            return new ExecutionResult(0, "hello from the sandbox", false);
        }, Duration.ofSeconds(30));

        ObjectNode args = mapper.createObjectNode().put("command", "echo hello from the sandbox");
        String output = tool.handler().apply(new Tool.Context("run-42", null, savedId::set), args);

        assertEquals("cid-123", savedId.get());
        assertEquals(3, commands.size());
        assertEquals(
                List.of("docker", "inspect", "-f", "{{.State.Running}}", "theharness-run-42"),
                commands.get(0)
        );

        Path expectedWorkspace = workspaceRoot.toAbsolutePath().normalize().resolve("run-42");
        assertEquals(
                List.of(
                        "docker", "run", "-d",
                        "--name", "theharness-run-42",
                        "--label", "app=theharness",
                        "--label", "run_id=run-42",
                        "--init",
                        "--memory", "1g",
                        "--memory-swap", "1g",
                        "--cpus", "1.0",
                        "--pids-limit", "256",
                        "--cap-drop", "ALL",
                        "--security-opt", "no-new-privileges",
                        "--network", "none",
                        "--mount", "type=bind,source=" + expectedWorkspace + ",target=/workspace",
                        "--workdir", "/workspace",
                        "theharness-sandbox:latest",
                        "sleep", "infinity"
                ),
                commands.get(1)
        );
        assertEquals(
                List.of("docker", "exec", "cid-123", "sh", "-c", "echo hello from the sandbox"),
                commands.get(2)
        );
        assertEquals("exit_code: 0\nhello from the sandbox", output);
        assertTrue(Files.isDirectory(expectedWorkspace), "the workspace directory must exist before the container starts");
    }

    @Test
    void keepsTheSameWorkspaceDirectoryForEveryCommandInARun(@TempDir Path workspaceRoot) throws Exception {
        List<Path> mounted = new ArrayList<>();
        AtomicReference<String> containerId = new AtomicReference<>("cid-123");

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), (cmd, timeout) -> {
            if ("inspect".equals(cmd.get(1))) {
                return new ExecutionResult(0, "true\n", false);
            }
            return new ExecutionResult(0, "ok", false);
        }, Duration.ofSeconds(30));

        tool.handler().apply(new Tool.Context("run-42", containerId.get(), id -> {}),
                mapper.createObjectNode().put("command", "touch notes.md"));

        Path workspace = workspaceRoot.resolve("run-42");
        Files.writeString(workspace.resolve("notes.md"), "survives the container");

        tool.handler().apply(new Tool.Context("run-42", containerId.get(), id -> {}),
                mapper.createObjectNode().put("command", "cat notes.md"));

        mounted.add(workspace);
        assertEquals("survives the container", Files.readString(mounted.get(0).resolve("notes.md")));
    }

    @Test
    void reusesRunningContainerWithoutCreatingNewOne(@TempDir Path workspaceRoot) {
        List<List<String>> commands = new ArrayList<>();
        AtomicReference<String> savedId = new AtomicReference<>();

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), (cmd, timeout) -> {
            commands.add(cmd);
            if ("inspect".equals(cmd.get(1))) {
                return new ExecutionResult(0, "true\n", false);
            }
            return new ExecutionResult(0, "ok", false);
        }, Duration.ofSeconds(30));

        String output = tool.handler().apply(
                new Tool.Context("run-42", "cid-123", savedId::set),
                mapper.createObjectNode().put("command", "ls")
        );

        assertEquals(null, savedId.get(), "the id was already in the run record, so there is nothing new to save");
        assertEquals(2, commands.size());
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "cid-123"), commands.get(0));
        assertEquals(List.of("docker", "exec", "cid-123", "sh", "-c", "ls"), commands.get(1));
        assertEquals("exit_code: 0\nok", output);
    }

    @Test
    void wakesStoppedContainerBeforeExec(@TempDir Path workspaceRoot) {
        List<List<String>> commands = new ArrayList<>();

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), (cmd, timeout) -> {
            commands.add(cmd);
            if ("inspect".equals(cmd.get(1))) {
                return new ExecutionResult(0, "false\n", false);
            }
            if ("start".equals(cmd.get(1))) {
                return new ExecutionResult(0, "cid-123\n", false);
            }
            return new ExecutionResult(0, "woke up", false);
        }, Duration.ofSeconds(30));

        String output = tool.handler().apply(
                new Tool.Context("run-42", "cid-123", id -> {}),
                mapper.createObjectNode().put("command", "cat /workspace/state")
        );

        assertEquals(3, commands.size());
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "cid-123"), commands.get(0));
        assertEquals(List.of("docker", "start", "cid-123"), commands.get(1));
        assertEquals(List.of("docker", "exec", "cid-123", "sh", "-c", "cat /workspace/state"), commands.get(2));
        assertEquals("exit_code: 0\nwoke up", output);
    }

    @Test
    void adoptsContainerByItsNameWhenTheRunRecordLostTheId(@TempDir Path workspaceRoot) {
        List<List<String>> commands = new ArrayList<>();
        AtomicReference<String> savedId = new AtomicReference<>();

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), (cmd, timeout) -> {
            commands.add(cmd);
            if ("inspect".equals(cmd.get(1))) {
                return new ExecutionResult(0, "true\n", false);
            }
            return new ExecutionResult(0, "still here", false);
        }, Duration.ofSeconds(30));

        String output = tool.handler().apply(
                new Tool.Context("run-42", null, savedId::set),
                mapper.createObjectNode().put("command", "ls /workspace")
        );

        assertEquals("theharness-run-42", savedId.get());
        assertEquals(2, commands.size());
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "theharness-run-42"), commands.get(0));
        assertEquals(List.of("docker", "exec", "theharness-run-42", "sh", "-c", "ls /workspace"), commands.get(1));
        assertEquals("exit_code: 0\nstill here", output);
    }

    @Test
    void recreatesContainerIfTheRecordedOneAndTheNamedOneAreGone(@TempDir Path workspaceRoot) {
        List<List<String>> commands = new ArrayList<>();
        AtomicReference<String> savedId = new AtomicReference<>();

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), (cmd, timeout) -> {
            commands.add(cmd);
            if ("inspect".equals(cmd.get(1))) {
                return new ExecutionResult(1, "Error: No such object", false);
            }
            if ("run".equals(cmd.get(1))) {
                return new ExecutionResult(0, "cid-new\n", false);
            }
            return new ExecutionResult(0, "fresh", false);
        }, Duration.ofSeconds(30));

        String output = tool.handler().apply(
                new Tool.Context("run-42", "cid-gone", savedId::set),
                mapper.createObjectNode().put("command", "pwd")
        );

        assertEquals("cid-new", savedId.get());
        assertEquals(4, commands.size());
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "cid-gone"), commands.get(0));
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "theharness-run-42"), commands.get(1));
        assertEquals("run", commands.get(2).get(1));
        assertEquals(List.of("docker", "exec", "cid-new", "sh", "-c", "pwd"), commands.get(3));
        assertEquals("exit_code: 0\nfresh", output);
    }

    @Test
    void rejectsBlankCommandWithoutInvokingDocker(@TempDir Path workspaceRoot) {
        AtomicReference<Boolean> called = new AtomicReference<>(false);
        Tool tool = DockerCommandTool.create(spec(workspaceRoot), (cmd, timeout) -> {
            called.set(true);
            return new ExecutionResult(0, "", false);
        }, Duration.ofSeconds(30));

        String output = tool.handler().apply(new Tool.Context("run-1"), mapper.createObjectNode().put("command", "   "));

        assertEquals(false, called.get());
        assertEquals("Error: 'command' must not be blank", output);
    }

    @Test
    void refusesARunIdThatWouldEscapeTheWorkspaceRoot(@TempDir Path workspaceRoot) {
        List<List<String>> commands = new ArrayList<>();
        Tool tool = DockerCommandTool.create(spec(workspaceRoot), (cmd, timeout) -> {
            commands.add(cmd);
            return new ExecutionResult(0, "should not run", false);
        }, Duration.ofSeconds(30));

        String output = tool.handler().apply(
                new Tool.Context("../../etc", null, id -> {}),
                mapper.createObjectNode().put("command", "ls")
        );

        assertTrue(output.startsWith("Error: Invalid runId for a workspace path"), output);
        assertTrue(commands.isEmpty(), "docker must not be invoked for an unsafe run id");
    }

    @Test
    void formatsNonZeroExitCodeAndTimeout(@TempDir Path workspaceRoot) {
        Tool failingTool = DockerCommandTool.create(spec(workspaceRoot),
                (cmd, timeout) -> {
                    if ("inspect".equals(cmd.get(1))) {
                        return new ExecutionResult(1, "", false);
                    }
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-1", false);
                    }
                    return new ExecutionResult(2, "sh: foo: not found", false);
                },
                Duration.ofSeconds(10));
        assertEquals(
                "exit_code: 2\nsh: foo: not found",
                failingTool.handler().apply(new Tool.Context("run-2"), mapper.createObjectNode().put("command", "foo"))
        );

        Tool timeoutTool = DockerCommandTool.create(spec(workspaceRoot),
                (cmd, timeout) -> {
                    if ("inspect".equals(cmd.get(1))) {
                        return new ExecutionResult(1, "", false);
                    }
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-2", false);
                    }
                    return new ExecutionResult(-1, "partial", true);
                },
                Duration.ofSeconds(10));
        assertEquals(
                "Command timed out after 10s\npartial",
                timeoutTool.handler().apply(new Tool.Context("run-3"), mapper.createObjectNode().put("command", "sleep 60"))
        );
    }

    @Test
    void removesAContainerForcefullyAndReportsFailureQuietly() {
        List<List<String>> commands = new ArrayList<>();
        boolean removed = DockerCommandTool.removeContainer("cid-123", (cmd, timeout) -> {
            commands.add(cmd);
            return new ExecutionResult(0, "cid-123", false);
        });

        assertTrue(removed);
        assertEquals(List.of(List.of("docker", "rm", "-f", "cid-123")), commands);

        assertFalse(DockerCommandTool.removeContainer("", (cmd, timeout) -> {
            throw new AssertionError("docker must not be invoked without a container reference");
        }));
        assertFalse(DockerCommandTool.removeContainer("cid-404", (cmd, timeout) ->
                new ExecutionResult(1, "Error: No such container: cid-404", false)));
    }

    @Test
    void sweepsOnlyTheContainersWhoseRunIsNoLongerLive() {
        List<List<String>> commands = new ArrayList<>();
        int removed = DockerCommandTool.sweepOrphans(Set.of("run-live"), (cmd, timeout) -> {
            commands.add(cmd);
            if ("ps".equals(cmd.get(1))) {
                return new ExecutionResult(0, "aaa111 run-live\nbbb222 run-dead\nccc333 \n", false);
            }
            return new ExecutionResult(0, "removed", false);
        });

        assertEquals(2, removed, "the dead run and the unlabelled leftover are both orphans");
        assertEquals(
                List.of("docker", "ps", "-a",
                        "--filter", "label=app=theharness",
                        "--format", "{{.ID}} {{.Label \"run_id\"}}"),
                commands.get(0)
        );
        assertEquals(List.of("docker", "rm", "-f", "bbb222"), commands.get(1));
        assertEquals(List.of("docker", "rm", "-f", "ccc333"), commands.get(2));
        assertEquals(3, commands.size());
    }

    @Test
    void sweepDoesNothingWhenDockerCannotList() {
        int removed = DockerCommandTool.sweepOrphans(Set.of("run-live"), (cmd, timeout) ->
                new ExecutionResult(1, "Cannot connect to the Docker daemon", false));
        assertEquals(0, removed);
    }

    @Test
    void schemaRequiresCommandString() {
        Tool tool = DockerCommandTool.create();
        assertEquals("run_command", tool.name());
        assertEquals("object", tool.parameters().path("type").asText());
        assertEquals("string", tool.parameters().path("properties").path("command").path("type").asText());
        assertTrue(tool.parameters().path("required").toString().contains("command"));
        assertTrue(tool.description().contains("/workspace"));
        assertTrue(tool.description().contains("no network access"));
    }

    @Test
    void specRejectsValuesThatWouldSmuggleExtraDockerArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> new SandboxSpec("debian:bookworm-slim --privileged", "none", "1g", "1.0", 256, Path.of("w")));
        assertThrows(IllegalArgumentException.class,
                () -> new SandboxSpec("debian:bookworm-slim", "none", "1g", "1.0", 0, Path.of("w")));
        assertThrows(IllegalArgumentException.class,
                () -> spec(Path.of("w")).workspaceFor("../escape"));
    }
}
