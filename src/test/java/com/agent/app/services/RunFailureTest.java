package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.conversations.InMemoryConversationStore;
import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.tools.SandboxExecutor;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletionException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A run that dies keeps the exception that killed it, not just a sentence: the errors view has
 * nothing to show without the class and the frames.
 */
class RunFailureTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static SandboxExecutor noSandbox() {
        return new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(0, "", false);
            }

            @Override
            public void release(String runId) {}

            @Override
            public int sweepOrphans(java.util.Set<String> liveRunIds) {
                return 0;
            }
        };
    }

    @Test
    void aRunThatThrowsKeepsTheExceptionOnTheRecord(@TempDir Path tempDir) {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        LLMService service = new LLMService(
                new ToolRegistry(),
                store,
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                noSandbox(),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("the model connection dropped mid-stream");
                }));

        assertThrows(RuntimeException.class, () -> service.start("run-boom", "do the thing"));

        RunRecord record = store.load("run-boom").orElseThrow();
        assertEquals(RunStatus.FAILED, record.status);
        assertNotNull(record.failure, "the run keeps the exception, not only the message");
        assertEquals("java.lang.IllegalStateException", record.failure.exception());
        assertEquals("the model connection dropped mid-stream", record.failure.message());
        assertEquals(1, record.failure.step());
        assertTrue(record.failure.at() > 0L);
        assertTrue(record.failure.stackTrace().contains("RunFailureTest"), record.failure.stackTrace());
        assertTrue(record.failure.stackTrace().contains("the model connection dropped mid-stream"));

        boolean hasFailureEvent = record.events.stream()
                .anyMatch(event -> "error".equals(event.kind()) && event.label() != null
                        && event.label().contains("IllegalStateException"));
        assertTrue(hasFailureEvent, "the timeline says which exception ended the run: " + record.events);
    }

    @Test
    void theFailureSurvivesTheStoreRoundTrip(@TempDir Path tempDir) {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        LLMService service = new LLMService(
                new ToolRegistry(),
                store,
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                noSandbox(),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("boom");
                }));

        assertThrows(RuntimeException.class, () -> service.start("run-round-trip", "go"));

        RunRecord reloaded = store.load("run-round-trip").orElseThrow();
        assertNotNull(reloaded.failure);
        assertEquals("java.lang.IllegalStateException", reloaded.failure.exception());
        assertTrue(reloaded.failure.stackTrace().contains("java.lang.IllegalStateException: boom"));
    }

    @Test
    void aModelFailureIsNamedAsTheModelBoundary(@TempDir Path tempDir) {
        LLMService service = new LLMService(
                new ToolRegistry(),
                new FileRunStore(tempDir.resolve("runs")),
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                noSandbox(),
                new CannedModelProvider(body -> {
                    throw new ModelCallException("model said 429");
                }));

        assertThrows(RuntimeException.class, () -> service.start("run-model", "go"));

        RunRecord record = service.getRun("run-model", null);
        assertNotNull(record.failure);
        assertEquals("model", record.failure.kind());
        assertEquals("com.agent.app.services.ModelCallException", record.failure.exception());
    }

    @Test
    void aNotedFailureFillsInOnceAndKeepsTheFirstCause(@TempDir Path tempDir) {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        LLMService service = new LLMService(
                new ToolRegistry(),
                store,
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                noSandbox(),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("boom");
                }));
        assertThrows(RuntimeException.class, () -> service.start("run-noted", "go"));
        String first = store.load("run-noted").orElseThrow().failure.stackTrace();

        service.noteFailure("run-noted", new IllegalArgumentException("something later"));

        RunRecord record = store.load("run-noted").orElseThrow();
        assertEquals("java.lang.IllegalStateException", record.failure.exception(),
                "a second failure must not overwrite the cause with a symptom");
        assertEquals(first, record.failure.stackTrace());
    }

    @Test
    void onlyFailedRunsAppearInTheFailuresList(@TempDir Path tempDir) {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        RunRecord completed = new RunRecord("run-ok", "fine");
        completed.userId = "user-a";
        completed.status = RunStatus.COMPLETED;
        store.save(completed);
        RunRecord failed = new RunRecord("run-bad", "broke");
        failed.userId = "user-a";
        failed.status = RunStatus.FAILED;
        failed.failure = new RunRecord.Failure(1L, "model", "java.io.IOException", "reset", "trace", 1);
        store.save(failed);
        RunRecord otherUser = new RunRecord("run-other", "theirs");
        otherUser.userId = "user-b";
        otherUser.status = RunStatus.FAILED;
        store.save(otherUser);

        List<RunRecord> mine = store.listRecentFailures("user-a", 10);

        assertEquals(1, mine.size());
        assertEquals("run-bad", mine.get(0).runId);
        assertFalse(mine.stream().anyMatch(run -> "run-other".equals(run.runId)),
                "one user never sees another user's failure");
    }
}
