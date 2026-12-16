package com.agent.app.conversations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.RunStatus;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConversationServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void aNewConversationStartsEmptyWithATitleFromThePrompt() {
        ConversationService service = new ConversationService(new FileConversationStore(tempDir));

        ConversationRecord conversation = service.create("user-1", "write a haiku\nand then explain it");

        assertEquals("write a haiku", conversation.title);
        assertEquals("user-1", conversation.userId);
        assertTrue(conversation.turns.isEmpty());
        assertTrue(service.forRun("no-such-run").isEmpty());
    }

    @Test
    void aTurnIsAppendedInOrderAndFinishedInPlace() {
        ConversationService service = new ConversationService(new FileConversationStore(tempDir));
        ConversationRecord conversation = service.create("user-1", "first");

        Turn first = service.startTurn(conversation.conversationId, "run-1", "first");
        Turn second = service.startTurn(conversation.conversationId, "run-2", "second");
        service.finishTurn(conversation.conversationId, first.turnId(), RunStatus.COMPLETED, "done", null);

        ConversationRecord reloaded = service.require(conversation.conversationId, "user-1");
        assertEquals(List.of(first.turnId(), second.turnId()), reloaded.turnIds());
        assertEquals("done", reloaded.turn(first.turnId()).response());
        assertEquals(RunStatus.COMPLETED, reloaded.turn(first.turnId()).status());
        assertEquals(RunStatus.IN_PROGRESS, reloaded.turn(second.turnId()).status());
    }

    @Test
    void finishingTwiceReplacesTheTurnInsteadOfAddingOne() {
        ConversationService service = new ConversationService(new FileConversationStore(tempDir));
        ConversationRecord conversation = service.create("user-1", "run it");
        Turn turn = service.startTurn(conversation.conversationId, "run-1", "run it");

        service.finishTurn(conversation.conversationId, turn.turnId(), RunStatus.COMPLETED, "done", null);
        service.finishTurn(conversation.conversationId, turn.turnId(), RunStatus.CANCELLED, null, "cancelled");

        ConversationRecord reloaded = service.require(conversation.conversationId, "user-1");
        assertEquals(1, reloaded.turns.size());
        assertEquals(RunStatus.CANCELLED, reloaded.turns.get(0).status());
        assertNull(reloaded.turns.get(0).response());
    }

    @Test
    void finishingATurnThatIsNotThereIsHarmless() {
        ConversationService service = new ConversationService(new FileConversationStore(tempDir));
        ConversationRecord conversation = service.create("user-1", "x");

        assertTrue(service.finishTurn(conversation.conversationId, "missing-turn", RunStatus.FAILED, null, "boom").isEmpty());
        assertTrue(service.finishTurn(null, "missing-turn", RunStatus.FAILED, null, "boom").isEmpty());
    }

    @Test
    void refusesAnotherUsersConversationAndAMissingOne() {
        ConversationService service = new ConversationService(new FileConversationStore(tempDir));
        ConversationRecord conversation = service.create("user-1", "mine");

        assertThrows(SecurityException.class, () -> service.require(conversation.conversationId, "user-2"));
        assertThrows(NoSuchElementException.class, () -> service.require("not-a-conversation", "user-1"));
    }

    @Test
    void findsTheConversationThatOwnsARun() {
        ConversationService service = new ConversationService(new FileConversationStore(tempDir));
        ConversationRecord conversation = service.create("user-1", "hello");
        service.startTurn(conversation.conversationId, "run-7", "hello");

        assertEquals(conversation.conversationId, service.forRun("run-7").orElseThrow().conversationId);
    }

    @Test
    void concurrentTurnAppendsAllLand() throws Exception {
        ConversationService service = new ConversationService(new FileConversationStore(tempDir));
        ConversationRecord conversation = service.create("user-1", "load");
        int threads = 8;
        int turnsPerThread = 5;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Throwable> failures = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            final int threadIndex = t;
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < turnsPerThread; i++) {
                        service.startTurn(conversation.conversationId, "run-" + threadIndex + "-" + i, "turn " + i);
                    }
                } catch (Throwable e) {
                    synchronized (failures) {
                        failures.add(e);
                    }
                } finally {
                    done.countDown();
                }
            });
            worker.start();
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "workers did not finish");

        assertTrue(failures.isEmpty(), "no append may fail: " + failures);
        ConversationRecord reloaded = service.require(conversation.conversationId, "user-1");
        assertEquals(threads * turnsPerThread, reloaded.turns.size(),
                "a lost append here means two runs in one conversation overwrote each other");
    }
}
