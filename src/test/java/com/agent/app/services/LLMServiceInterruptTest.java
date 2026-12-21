package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.tools.SandboxExecutor;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A deploy, a node drain or a kill -TERM ends this JVM while runs are in flight. What happens to
 * those runs is the difference between work that can be picked up again and work that looks like the
 * user cancelled it, so it is pinned down here.
 */
class LLMServiceInterruptTest {

    @TempDir
    Path tempDir;

    @Test
    void aRunInFlightWhenTheProcessStopsIsRecordedInterruptedAndResumable() throws Exception {
        CountDownLatch inModelCall = new CountDownLatch(1);
        CountDownLatch releaseModelCall = new CountDownLatch(1);
        LLMService service = serviceWith(new CannedModelProvider(body -> {
            inModelCall.countDown();
            try {
                releaseModelCall.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));

        CompletableFuture<LLMService.RunResult> run = service.startAsync("run-shutdown", "do some work", "user-A");
        assertTrue(inModelCall.await(5, TimeUnit.SECONDS), "the run reached its model call");

        int interrupted = service.interruptActiveRuns("the harness is shutting down");
        releaseModelCall.countDown();

        assertEquals(1, interrupted, "one in-flight run was told to stop");
        CompletionException failure = org.junit.jupiter.api.Assertions.assertThrows(
                CompletionException.class, run::join);
        assertTrue(failure.getCause() instanceof java.util.concurrent.CancellationException,
                "the caller's future ends instead of hanging: " + failure.getCause());

        RunRecord record = service.getRun("run-shutdown", "user-A");
        assertEquals(RunStatus.INTERRUPTED, record.status);
        assertTrue(record.error.contains("resume with retry_running=true"), record.error);
        assertFalse(record.error.contains("cancelled by user"), record.error);
        assertEquals(0, service.activeRuns(), "the slot was given back");
    }

    @Test
    void aUserCancelStillReadsAsACancelAndNotAsAnInterruption() throws Exception {
        CountDownLatch inModelCall = new CountDownLatch(1);
        CountDownLatch releaseModelCall = new CountDownLatch(1);
        LLMService service = serviceWith(new CannedModelProvider(body -> {
            inModelCall.countDown();
            try {
                releaseModelCall.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));

        CompletableFuture<LLMService.RunResult> run = service.startAsync("run-cancel", "work", "user-A");
        assertTrue(inModelCall.await(5, TimeUnit.SECONDS));
        service.cancelRun("run-cancel", "user-A");
        releaseModelCall.countDown();

        org.junit.jupiter.api.Assertions.assertThrows(CompletionException.class, run::join);
        RunRecord record = service.getRun("run-cancel", "user-A");
        assertEquals(RunStatus.CANCELLED, record.status);
        assertEquals("Run cancelled by user", record.error);
    }

    private LLMService serviceWith(ModelProvider provider) {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        SandboxExecutor executor = new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(0, "", false);
            }

            @Override
            public void release(String runId) {
            }

            @Override
            public int sweepOrphans(Set<String> liveRunIds) {
                return 0;
            }
        };
        return new LLMService(
                new ToolRegistry(),
                new FileRunStore(tempDir.resolve("runs")),
                new RunEventBus(),
                workspaces,
                executor,
                provider);
    }
}
