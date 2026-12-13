package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.tools.DockerCommandTool.ExecutionResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

class DockerCommandToolTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void createsPersistentContainerSavesIdAndExecsCommand() {
        List<List<String>> commands = new ArrayList<>();
        AtomicReference<String> savedId = new AtomicReference<>();

        Tool tool = DockerCommandTool.create("alpine:latest", (cmd, timeout) -> {
            commands.add(cmd);
            if ("run".equals(cmd.get(1))) {
                return new ExecutionResult(0, "cid-123\n", false);
            }
            return new ExecutionResult(0, "hello from alpine", false);
        }, Duration.ofSeconds(30));

        ObjectNode args = mapper.createObjectNode().put("command", "echo hello from alpine");
        String output = tool.handler().apply(new Tool.Context("run-42", null, savedId::set), args);

        assertEquals("cid-123", savedId.get());
        assertEquals(2, commands.size());
        assertEquals(
                List.of("docker", "run", "-d", "--label", "run_id=run-42", "alpine:latest", "sleep", "infinity"),
                commands.get(0)
        );
        assertEquals(
                List.of("docker", "exec", "cid-123", "sh", "-c", "echo hello from alpine"),
                commands.get(1)
        );
        assertEquals("exit_code: 0\nhello from alpine", output);
    }

    @Test
    void reusesRunningContainerWithoutCreatingNewOne() {
        List<List<String>> commands = new ArrayList<>();
        AtomicReference<String> updatedId = new AtomicReference<>();

        Tool tool = DockerCommandTool.create("alpine:latest", (cmd, timeout) -> {
            commands.add(cmd);
            if ("inspect".equals(cmd.get(1))) {
                return new ExecutionResult(0, "true\n", false);
            }
            return new ExecutionResult(0, "ok", false);
        }, Duration.ofSeconds(30));

        String output = tool.handler().apply(
                new Tool.Context("run-42", "cid-123", updatedId::set),
                mapper.createObjectNode().put("command", "ls")
        );

        assertEquals(null, updatedId.get());
        assertEquals(2, commands.size());
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "cid-123"), commands.get(0));
        assertEquals(List.of("docker", "exec", "cid-123", "sh", "-c", "ls"), commands.get(1));
        assertEquals("exit_code: 0\nok", output);
    }

    @Test
    void wakesStoppedContainerBeforeExec() {
        List<List<String>> commands = new ArrayList<>();

        Tool tool = DockerCommandTool.create("alpine:latest", (cmd, timeout) -> {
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
                mapper.createObjectNode().put("command", "cat /tmp/state")
        );

        assertEquals(3, commands.size());
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "cid-123"), commands.get(0));
        assertEquals(List.of("docker", "start", "cid-123"), commands.get(1));
        assertEquals(List.of("docker", "exec", "cid-123", "sh", "-c", "cat /tmp/state"), commands.get(2));
        assertEquals("exit_code: 0\nwoke up", output);
    }

    @Test
    void recreatesContainerIfPreviousContainerWasDeleted() {
        List<List<String>> commands = new ArrayList<>();
        AtomicReference<String> updatedId = new AtomicReference<>();

        Tool tool = DockerCommandTool.create("alpine:latest", (cmd, timeout) -> {
            commands.add(cmd);
            if ("inspect".equals(cmd.get(1))) {
                return new ExecutionResult(1, "Error: No such object: cid-gone", false);
            }
            if ("run".equals(cmd.get(1))) {
                return new ExecutionResult(0, "cid-new\n", false);
            }
            return new ExecutionResult(0, "fresh", false);
        }, Duration.ofSeconds(30));

        String output = tool.handler().apply(
                new Tool.Context("run-42", "cid-gone", updatedId::set),
                mapper.createObjectNode().put("command", "pwd")
        );

        assertEquals("cid-new", updatedId.get());
        assertEquals(3, commands.size());
        assertEquals("run", commands.get(1).get(1));
        assertEquals(List.of("docker", "exec", "cid-new", "sh", "-c", "pwd"), commands.get(2));
        assertEquals("exit_code: 0\nfresh", output);
    }

    @Test
    void rejectsBlankCommandWithoutInvokingDocker() {
        AtomicReference<Boolean> called = new AtomicReference<>(false);
        Tool tool = DockerCommandTool.create("alpine:latest", (cmd, timeout) -> {
            called.set(true);
            return new ExecutionResult(0, "", false);
        }, Duration.ofSeconds(30));

        String output = tool.handler().apply(new Tool.Context("run-1"), mapper.createObjectNode().put("command", "   "));

        assertEquals(false, called.get());
        assertEquals("Error: 'command' must not be blank", output);
    }

    @Test
    void formatsNonZeroExitCodeAndTimeout() {
        Tool failingTool = DockerCommandTool.create("alpine:latest",
                (cmd, timeout) -> {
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

        Tool timeoutTool = DockerCommandTool.create("alpine:latest",
                (cmd, timeout) -> {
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
    void schemaRequiresCommandString() {
        Tool tool = DockerCommandTool.create();
        assertEquals("run_command", tool.name());
        assertEquals("object", tool.parameters().path("type").asText());
        assertEquals("string", tool.parameters().path("properties").path("command").path("type").asText());
        assertTrue(tool.parameters().path("required").toString().contains("command"));
    }
}
