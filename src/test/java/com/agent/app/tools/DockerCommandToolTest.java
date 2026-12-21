package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
    void anOutOfMemoryKillSaysSoInsteadOfBareNumber(@TempDir Path workspaceRoot) {
        WorkspaceManager workspaces = new WorkspaceManager(workspaceRoot);
        SandboxExecutor killed = new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(137, "Killed", false);
            }

            @Override public void release(String runId) {}
            @Override public int sweepOrphans(Set<String> liveRunIds) { return 0; }
        };

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), killed, workspaces, Duration.ofSeconds(30));
        String output = tool.handler().apply(
                new Tool.Context("run-oom"),
                mapper.createObjectNode().put("command", "python build.py"));

        assertTrue(output.contains("137"), output);
        assertTrue(output.contains("out of memory"), output);
        assertTrue(DockerCommandTool.isFailure(output), "a killed command is a failed tool call");
    }

    @Test
    void delegatesRunCommandWithWorkspaceAndFormatsOutput(@TempDir Path workspaceRoot) {
        AtomicReference<Path> seenWorkspace = new AtomicReference<>();
        AtomicReference<String> seenCommand = new AtomicReference<>();
        WorkspaceManager workspaces = new WorkspaceManager(workspaceRoot);

        SandboxExecutor fakeExecutor = new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                seenWorkspace.set(request.workspace());
                seenCommand.set(request.command());
                return new ExecutionResult(0, "hello from sandbox", false);
            }

            @Override public void release(String runId) {}
            @Override public int sweepOrphans(Set<String> liveRunIds) { return 0; }
        };

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), fakeExecutor, workspaces, Duration.ofSeconds(30));
        String output = tool.handler().apply(
                new Tool.Context("run-42"),
                mapper.createObjectNode().put("command", "echo hello")
        );

        assertEquals("exit_code: 0\nhello from sandbox", output);
        assertEquals("echo hello", seenCommand.get());
        assertTrue(Files.isDirectory(seenWorkspace.get()));
        assertTrue(seenWorkspace.get().endsWith("run-42"));
    }

    @Test
    void aCleanExitIsNotAFailureAndAnythingElseIs(@TempDir Path workspaceRoot) {
        WorkspaceManager workspaces = new WorkspaceManager(workspaceRoot);
        ObjectNode args = mapper.createObjectNode().put("command", "git clone https://github.com/owner/name");

        Tool clean = DockerCommandTool.create(spec(workspaceRoot), exitWith(0, "done"), workspaces, Duration.ofSeconds(30));
        Tool failing = DockerCommandTool.create(spec(workspaceRoot), exitWith(128, "fatal: could not resolve host: github.com"), workspaces, Duration.ofSeconds(30));

        String cleanOutput = clean.handler().apply(new Tool.Context("run-clean"), args);
        String failedOutput = failing.handler().apply(new Tool.Context("run-failed"), args);

        assertFalse(clean.isFailure(cleanOutput), cleanOutput);
        assertTrue(failing.isFailure(failedOutput), failedOutput);
        assertTrue(failing.isFailure("Command timed out after 60s"), "a timeout is a failure");
        assertTrue(failing.isFailure("Command cancelled"), "a cancel is a failure");
        assertTrue(failing.isFailure("Error: 'command' must not be blank"), "a refused command is a failure");
    }

    private static SandboxExecutor exitWith(int exitCode, String output) {
        return new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(exitCode, output, false);
            }

            @Override public void release(String runId) {}
            @Override public int sweepOrphans(Set<String> liveRunIds) { return 0; }
        };
    }

    @Test
    void reportsTheContainerOnceTheSandboxIsReadyForTheCommand(@TempDir Path workspaceRoot) {
        AtomicReference<String> reported = new AtomicReference<>();
        SandboxExecutor fakeExecutor = new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                request.onSandboxReady().accept("theharness-" + request.runId());
                return new ExecutionResult(0, "ok", false);
            }

            @Override public void release(String runId) {}
            @Override public int sweepOrphans(Set<String> liveRunIds) { return 0; }
        };

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), fakeExecutor, new WorkspaceManager(workspaceRoot), Duration.ofSeconds(30));
        Tool.Context context = new Tool.Context(
                "run-7",
                workspaceRoot,
                new Tool.Execution(chunk -> {}, hook -> {}, () -> false, reported::set, null, null)
        );

        String output = tool.handler().apply(context, mapper.createObjectNode().put("command", "true"));

        assertEquals("exit_code: 0\nok", output);
        assertEquals("theharness-run-7", reported.get());
    }

    @Test
    void rejectsBlankCommandAndTraversalRunId(@TempDir Path workspaceRoot) {
        WorkspaceManager workspaces = new WorkspaceManager(workspaceRoot);
        SandboxExecutor fakeExecutor = new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                throw new AssertionError("Should not execute");
            }
            @Override public void release(String runId) {}
            @Override public int sweepOrphans(Set<String> liveRunIds) { return 0; }
        };

        Tool tool = DockerCommandTool.create(spec(workspaceRoot), fakeExecutor, workspaces, Duration.ofSeconds(30));

        assertEquals("Error: 'command' must not be blank",
                tool.handler().apply(new Tool.Context("run-42"), mapper.createObjectNode().put("command", "   ")));

        String traversal = tool.handler().apply(
                new Tool.Context("../escape"),
                mapper.createObjectNode().put("command", "pwd")
        );
        assertTrue(traversal.startsWith("Error: Invalid runId for a workspace path"), traversal);
    }

    @Test
    void formatsNonZeroExitCodeAndTimeout(@TempDir Path workspaceRoot) {
        WorkspaceManager workspaces = new WorkspaceManager(workspaceRoot);

        Tool failingTool = DockerCommandTool.create(spec(workspaceRoot), new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(2, "sh: foo: not found", false);
            }
            @Override public void release(String runId) {}
            @Override public int sweepOrphans(Set<String> liveRunIds) { return 0; }
        }, workspaces, Duration.ofSeconds(30));
        assertEquals("exit_code: 2\nsh: foo: not found",
                failingTool.handler().apply(new Tool.Context("run-1"), mapper.createObjectNode().put("command", "foo")));

        Tool timeoutTool = DockerCommandTool.create(spec(workspaceRoot), new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(-1, "partial", true);
            }
            @Override public void release(String runId) {}
            @Override public int sweepOrphans(Set<String> liveRunIds) { return 0; }
        }, workspaces, Duration.ofSeconds(12));
        assertEquals("Command timed out after 12s\npartial",
                timeoutTool.handler().apply(new Tool.Context("run-2"), mapper.createObjectNode().put("command", "sleep 60")));
    }

    @Test
    void schemaAndSpecValidation() {
        Tool tool = DockerCommandTool.create(spec(Path.of("w")), new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(0, "", false);
            }
            @Override public void release(String runId) {}
            @Override public int sweepOrphans(Set<String> liveRunIds) { return 0; }
        }, new WorkspaceManager(Path.of("w")));
        assertEquals("run_command", tool.name());
        assertEquals("object", tool.parameters().path("type").asText());
        assertEquals("string", tool.parameters().path("properties").path("command").path("type").asText());
        assertTrue(tool.parameters().path("required").toString().contains("command"));
        assertTrue(tool.description().contains("/workspace"));
        assertTrue(tool.description().contains("no network access"));

        assertThrows(IllegalArgumentException.class,
                () -> new SandboxSpec("debian:bookworm-slim --privileged", "none", "1g", "1.0", 256, Path.of("w")));
        assertThrows(IllegalArgumentException.class,
                () -> new SandboxSpec("debian:bookworm-slim", "none", "1g", "1.0", 0, Path.of("w")));
        assertThrows(IllegalArgumentException.class,
                () -> spec(Path.of("w")).workspaceFor("../escape"));
    }
}
