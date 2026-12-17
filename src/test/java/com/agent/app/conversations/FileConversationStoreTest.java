package com.agent.app.conversations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.RunStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileConversationStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void savesAndLoadsTurnsInTheOrderTheyWereAsked() {
        FileConversationStore store = new FileConversationStore(tempDir);
        ConversationRecord record = new ConversationRecord("conv-1", "user-1", "first line\nsecond line", 1_000L);
        record.turns.add(Turn.started("turn-1", "conv-1", "run-1", "first line", 1_000L));
        record.turns.add(Turn.started("turn-2", "conv-1", "run-2", "second line", 2_000L));
        record.updatedAt = 2_000L;
        store.save(record);

        ConversationRecord reloaded = store.load("conv-1").orElseThrow();

        assertEquals("conv-1", reloaded.conversationId);
        assertEquals("user-1", reloaded.userId);
        assertEquals("first line", reloaded.title, "a title is the first line of the prompt");
        assertEquals(List.of("turn-1", "turn-2"), reloaded.turnIds());
        assertEquals("run-2", reloaded.turn("turn-2").runId());
        assertEquals(RunStatus.IN_PROGRESS, reloaded.turn("turn-2").status());
    }

    @Test
    void overwritesARecordInPlaceSoTheTurnCountNeverDoubles() {
        FileConversationStore store = new FileConversationStore(tempDir);
        store.save(new ConversationRecord("conv-1", "user-1", "hi", 1_000L));
        ConversationRecord record = store.load("conv-1").orElseThrow();
        record.turns.add(Turn.started("turn-1", "conv-1", "run-1", "hi", 1_000L));
        store.save(record);
        store.save(record);

        assertEquals(1, store.load("conv-1").orElseThrow().turns.size());
    }

    @Test
    void listsMostRecentlyUpdatedFirst() {
        FileConversationStore store = new FileConversationStore(tempDir);
        ConversationRecord older = new ConversationRecord("conv-old", "user-1", "old", 1_000L);
        older.updatedAt = 1_000L;
        ConversationRecord newer = new ConversationRecord("conv-new", "user-1", "new", 2_000L);
        newer.updatedAt = 5_000L;
        store.save(older);
        store.save(newer);

        List<ConversationRecord> all = store.listAll();

        assertEquals(List.of("conv-new", "conv-old"), all.stream().map(c -> c.conversationId).toList());
    }

    @Test
    void missingConversationIsEmpty() {
        FileConversationStore store = new FileConversationStore(tempDir);
        assertTrue(store.load("never-created").isEmpty());
    }

    @Test
    void rejectsIdsThatCouldLeaveTheStoreDirectory() {
        FileConversationStore store = new FileConversationStore(tempDir);
        ConversationRecord escaping = new ConversationRecord();
        escaping.conversationId = "../escape";

        assertThrows(IllegalArgumentException.class, () -> store.save(escaping));
        assertThrows(IllegalArgumentException.class, () -> store.load("../escape"));
        assertThrows(IllegalArgumentException.class, () -> store.load(""));
        assertThrows(IllegalArgumentException.class, () -> store.load(null));
    }

    @Test
    void findsTheConversationForARunWithoutReadingTheRestOfTheDirectory() throws Exception {
        FileConversationStore store = new FileConversationStore(tempDir);
        store.save(conversationWithRun("conv-a", "run-1"));
        store.save(conversationWithRun("conv-b", "run-2"));

        assertEquals("conv-a", store.findByRunId("run-1").orElseThrow().conversationId);

        // A conversation nothing can read: a lookup that walked the directory would fail on it.
        Files.writeString(tempDir.resolve("conv-unreadable.json"), "{ not a conversation");

        assertEquals("conv-a", store.findByRunId("run-1").orElseThrow().conversationId,
                "a run the index already holds is one load, not a scan of every conversation");
    }

    @Test
    void theFirstLookupIndexesEveryRunInTheDirectory() {
        FileConversationStore writer = new FileConversationStore(tempDir);
        writer.save(conversationWithRun("conv-a", "run-1"));
        writer.save(conversationWithRun("conv-b", "run-2"));

        FileConversationStore reader = new FileConversationStore(tempDir);

        assertEquals("conv-b", reader.findByRunId("run-2").orElseThrow().conversationId);
        assertEquals("conv-a", reader.findByRunId("run-1").orElseThrow().conversationId);
        assertTrue(reader.findByRunId("run-never-ran").isEmpty());
    }

    @Test
    void findsARunAnotherProcessWroteAfterTheIndexWasBuilt() {
        FileConversationStore reader = new FileConversationStore(tempDir);
        reader.save(conversationWithRun("conv-a", "run-1"));
        reader.findByRunId("run-1");

        FileConversationStore otherProcess = new FileConversationStore(tempDir);
        otherProcess.save(conversationWithRun("conv-b", "run-2"));

        assertEquals("conv-b", reader.findByRunId("run-2").orElseThrow().conversationId,
                "the directory changed under the index, so the index is read again");
    }

    @Test
    void aPageStopsAtTheLimitAndKeepsTheNewestFirst() throws Exception {
        FileConversationStore store = new FileConversationStore(tempDir);
        for (int i = 1; i <= 30; i++) {
            ConversationRecord record = new ConversationRecord("conv-" + i, "user-1", "question " + i, 1_000L * i);
            record.updatedAt = 1_000L * i;
            store.save(record);
            // Explicit stamps, so the order this asserts is the order on disk and not the clock's.
            Files.setLastModifiedTime(tempDir.resolve("conv-" + i + ".json"), FileTime.fromMillis(1_000L * i));
        }
        store.save(new ConversationRecord("conv-other", "user-2", "not mine", 999_000L));
        Files.setLastModifiedTime(tempDir.resolve("conv-other.json"), FileTime.fromMillis(999_000L));

        List<ConversationRecord> page = store.listRecent("user-1", 3);

        assertEquals(List.of("conv-30", "conv-29", "conv-28"),
                page.stream().map(record -> record.conversationId).toList());
    }

    private static ConversationRecord conversationWithRun(String conversationId, String runId) {
        ConversationRecord record = new ConversationRecord(conversationId, "user-1", "a question", 1_000L);
        record.turns.add(Turn.started("turn-" + runId, conversationId, runId, "a question", 1_000L));
        return record;
    }
}
