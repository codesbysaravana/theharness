package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.agent.app.runs.InMemoryRunStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.RunAdmission.CapacityException;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The global cap protects the box. These tests are about the other one: one user must not be able to
 * hold every slot, and the slot they do hold must come back on every way a run can end.
 */
class UserRunCapTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode answer() throws Exception {
        return MAPPER.readTree("""
                {
                  "id": "resp_1",
                  "output": [
                    { "type": "message", "content": [ { "type": "output_text", "text": "ok" } ] }
                  ]
                }
                """);
    }

    /**
     * A provider whose first {@code blockingCalls} answers wait until the test lets them finish, so a
     * run can be observed mid-flight; every later call answers at once.
     */
    private static LLMService blockingService(int globalCap, int blockingCalls, CountDownLatch entered, CountDownLatch allowFinish) {
        AtomicInteger calls = new AtomicInteger();
        return new LLMService(new ToolRegistry(), new InMemoryRunStore(), globalCap, new CannedModelProvider(body -> {
            if (calls.incrementAndGet() <= blockingCalls) {
                entered.countDown();
                assertTrue(allowFinish.await(10, TimeUnit.SECONDS), "the test should have let this run finish");
            }
            return answer();
        }));
    }

    @Test
    void oneUsersRunsCannotStarveAnotherUser() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch allowFinish = new CountDownLatch(1);
        LLMService service = blockingService(8, 2, entered, allowFinish);
        service.configurePerUserCap(2);
        service.configureQueue(4, Duration.ofSeconds(10));

        CompletableFuture<LLMService.RunResult> first = service.startAsync("run-a1", "hi", "user-a");
        CompletableFuture<LLMService.RunResult> second = service.startAsync("run-a2", "hi", "user-a");
        assertTrue(entered.await(10, TimeUnit.SECONDS), "user-a's two runs should both be in flight");
        assertEquals(2, service.activeRunsFor("user-a"));

        // The third run for user-a is refused: it is over their cap, not the box's.
        CompletableFuture<LLMService.RunResult> third = service.startAsync("run-a3", "hi", "user-a");
        assertTrue(third.isCompletedExceptionally());
        CompletionException refused = assertThrows(CompletionException.class, third::join);
        assertTrue(refused.getCause() instanceof CapacityException, String.valueOf(refused.getCause()));
        CapacityException cap = (CapacityException) refused.getCause();
        assertEquals(RunAdmission.PER_USER_RETRY_AFTER_SECONDS, cap.retryAfterSeconds());
        assertTrue(cap.getMessage().contains("MAX_RUNS_PER_USER"), cap.getMessage());
        assertEquals(2, service.activeRunsFor("user-a"), "a refused run must not be counted");

        // Another user is untouched by any of that and gets a slot of their own while user-a is full.
        assertEquals("ok", service.startAsync("run-b1", "hi", "user-b").get(10, TimeUnit.SECONDS).response());

        allowFinish.countDown();
        assertEquals("ok", first.get(10, TimeUnit.SECONDS).response());
        assertEquals("ok", second.get(10, TimeUnit.SECONDS).response());
        assertEquals(0, service.activeRunsFor("user-a"));
    }

    @Test
    void theSlotComesBackOnCompletion() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        LLMService service = blockingService(8, 1, entered, allowFinish);
        service.configurePerUserCap(1);

        CompletableFuture<LLMService.RunResult> first = service.startAsync("run-1", "hi", "user-a");
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        assertEquals(1, service.activeRunsFor("user-a"));

        allowFinish.countDown();
        first.get(10, TimeUnit.SECONDS);

        assertEquals(0, service.activeRunsFor("user-a"));
        // And the user can start again, which is the whole point of the release.
        assertEquals("ok", service.startAsync("run-2", "hi", "user-a").get(10, TimeUnit.SECONDS).response());
    }

    @Test
    void theSlotComesBackWhenTheRunFails() {
        LLMService service = new LLMService(
                new ToolRegistry(),
                new InMemoryRunStore(),
                8,
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("provider is down");
                })
        );
        service.configurePerUserCap(1);

        assertThrows(Exception.class, () -> service.startAsync("run-fail", "hi", "user-a").join());
        assertEquals(0, service.activeRunsFor("user-a"), "a failed run must not keep the user's slot");

        // A second attempt is admitted rather than refused, which it would not be if the slot leaked.
        assertThrows(Exception.class, () -> service.startAsync("run-fail-2", "hi", "user-a").join());
        assertEquals(0, service.activeRunsFor("user-a"));
    }

    @Test
    void theSlotComesBackWhenTheRunIsCancelled(@TempDir java.nio.file.Path runsDir) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        // A file store on purpose: its read does not take the run lock, so a cancel can reach a run
        // that is still working. The in-memory store reads under the lock the run thread holds.
        LLMService service = new LLMService(new ToolRegistry(), new com.agent.app.runs.FileRunStore(runsDir), 8, new CannedModelProvider(body -> {
            entered.countDown();
            // A model call that takes a moment, so the cancel lands while the run is still working.
            Thread.sleep(300L);
            return answer();
        }));
        service.configurePerUserCap(1);

        CompletableFuture<LLMService.RunResult> run = service.startAsync("run-1", "hi", "user-a");
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        assertEquals(1, service.activeRunsFor("user-a"));

        // Cancelling marks the run at once and then waits for the run thread to stop, which is also
        // when the slot goes back.
        service.cancelRun("run-1", "user-a");
        assertThrows(Exception.class, () -> run.get(10, TimeUnit.SECONDS));
        assertEquals(0, service.activeRunsFor("user-a"), "a cancelled run must give the slot back");

        assertEquals("ok", service.startAsync("run-2", "hi", "user-a").get(10, TimeUnit.SECONDS).response());
    }

    @Test
    void aRunLeftRunningByAnEarlierProcessDoesNotHoldTheUsersSlot() throws Exception {
        // What a dead process leaves behind: a record that still says RUNNING, and no thread anywhere.
        // The counts live in the process, so a new one starts at zero and there is nothing to leak.
        InMemoryRunStore store = new InMemoryRunStore();
        RunRecord stale = new RunRecord("run-stale", "hi");
        stale.userId = "user-a";
        stale.status = RunStatus.RUNNING;
        stale.startedAt = System.currentTimeMillis() - 600_000L;
        stale.lastHeartbeatAt = stale.startedAt;
        store.save(stale);

        LLMService service = new LLMService(new ToolRegistry(), store, 8, new CannedModelProvider(body -> answer()));
        service.configurePerUserCap(1);

        assertEquals(0, service.activeRunsFor("user-a"));
        assertEquals("ok", service.startAsync("run-new", "hi", "user-a").get(10, TimeUnit.SECONDS).response());
        assertEquals(0, service.activeRunsFor("user-a"));
    }

    @Test
    void aCapOfZeroMeansNoPerUserLimit() throws Exception {
        CountDownLatch entered = new CountDownLatch(3);
        CountDownLatch allowFinish = new CountDownLatch(1);
        LLMService service = blockingService(8, 3, entered, allowFinish);
        service.configurePerUserCap(0);

        CompletableFuture<LLMService.RunResult> a = service.startAsync("run-1", "hi", "user-a");
        CompletableFuture<LLMService.RunResult> b = service.startAsync("run-2", "hi", "user-a");
        CompletableFuture<LLMService.RunResult> c = service.startAsync("run-3", "hi", "user-a");
        assertTrue(entered.await(10, TimeUnit.SECONDS), "with no per-user cap all three should be in flight");

        allowFinish.countDown();
        assertEquals("ok", a.get(10, TimeUnit.SECONDS).response());
        assertEquals("ok", b.get(10, TimeUnit.SECONDS).response());
        assertEquals("ok", c.get(10, TimeUnit.SECONDS).response());
    }

    @Test
    void theBlockingFormHoldsAndReleasesTheSameSlot() {
        RunAdmission admission = new RunAdmission(4, 1, Runnable::run);
        try (RunAdmission.Permit permit = admission.acquire("user-a", "run-1")) {
            assertEquals(1, admission.activeRunsFor("user-a"));
            CapacityException refused = assertThrows(
                    CapacityException.class, () -> admission.acquire("user-a", "run-2"));
            assertEquals(RunAdmission.PER_USER_RETRY_AFTER_SECONDS, refused.retryAfterSeconds());
        }
        assertEquals(0, admission.activeRunsFor("user-a"));
        try (RunAdmission.Permit permit = admission.acquire("user-a", "run-3")) {
            assertEquals(1, admission.activeRunsFor("user-a"));
        }
    }
}
