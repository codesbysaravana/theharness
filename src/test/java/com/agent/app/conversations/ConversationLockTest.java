package com.agent.app.conversations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.RunStatus;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Two harness processes over one directory used to be able to read the same conversation and write it
 * back with one turn missing, because the only lock was a map inside one process. The store now hands
 * out a lock per conversation, and these are the tests that it covers the whole append and that the
 * entries do not pile up for every conversation the process ever touched.
 */
class ConversationLockTest {

    @TempDir
    Path tempDir;

    @Test
    void twoServicesOverOneDirectoryDoNotLoseEachOthersTurns() throws Exception {
        ConversationService first = new ConversationService(new FileConversationStore(tempDir));
        ConversationService second = new ConversationService(new FileConversationStore(tempDir));
        ConversationRecord conversation = first.create("user-1", "both of us");
        ConversationService[] services = {first, second};

        int threads = 8;
        int turnsPerThread = 5;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Throwable> failures = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            final int index = t;
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    ConversationService service = services[index % services.length];
                    for (int i = 0; i < turnsPerThread; i++) {
                        service.startTurn(conversation.conversationId, "run-" + index + "-" + i, "turn " + i);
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

        ConversationRecord reloaded = first.require(conversation.conversationId, "user-1");
        assertEquals(threads * turnsPerThread, reloaded.turns.size(),
                "a lost append here is two writers over one conversation, which is the two-process bug");
    }

    @Test
    void theAppendWaitsForALockSomebodyElseHolds() throws Exception {
        FileConversationStore store = new FileConversationStore(tempDir);
        ConversationService service = new ConversationService(store);
        ConversationRecord conversation = service.create("user-1", "wait for me");

        CountDownLatch attempted = new CountDownLatch(1);
        CountDownLatch appended = new CountDownLatch(1);
        try (ConversationStore.ConversationLock held = store.acquireLock(conversation.conversationId)) {
            Thread other = new Thread(() -> {
                attempted.countDown();
                service.startTurn(conversation.conversationId, "run-blocked", "second turn");
                appended.countDown();
            });
            other.start();
            assertTrue(attempted.await(5, TimeUnit.SECONDS));
            assertEquals(1L, appended.getCount(), "the append must not write while the lock is held");
            assertEquals(0, store.load(conversation.conversationId).orElseThrow().turns.size());
        }

        assertTrue(appended.await(10, TimeUnit.SECONDS), "the append should go through once the lock is free");
        assertEquals(1, store.load(conversation.conversationId).orElseThrow().turns.size());
    }

    @Test
    void theLockMapEmptiesWhenNobodyHoldsALock() {
        FileConversationStore fileStore = new FileConversationStore(tempDir);
        ConversationService service = new ConversationService(fileStore);
        for (int i = 0; i < 20; i++) {
            ConversationRecord conversation = service.create("user-1", "conversation " + i);
            Turn turn = service.startTurn(conversation.conversationId, "run-" + i, "question " + i);
            service.finishTurn(conversation.conversationId, turn.turnId(), RunStatus.COMPLETED, "ok", null);
        }
        assertEquals(0, fileStore.activeLockCount(),
                "an entry per conversation ever touched is the leak this cleans up");

        InMemoryConversationStore memoryStore = new InMemoryConversationStore();
        ConversationService memoryService = new ConversationService(memoryStore);
        for (int i = 0; i < 20; i++) {
            ConversationRecord conversation = memoryService.create("user-1", "conversation " + i);
            memoryService.startTurn(conversation.conversationId, "run-" + i, "question " + i);
        }
        assertEquals(0, memoryStore.activeLockCount());
    }
}
