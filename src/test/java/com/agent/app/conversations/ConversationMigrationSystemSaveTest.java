package com.agent.app.conversations;

import com.agent.app.runs.FencedRunException;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;
import com.agent.app.workspace.WorkspaceManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The migration runs at startup, before any worker holds a lease. A store that fences its writes
 * (PostgresRunStore) refuses a plain save() without one, so the migration has to go through
 * saveSystem(). This pins that down without needing a live database: the fake store below refuses
 * exactly the way the Postgres one does.
 */
class ConversationMigrationSystemSaveTest {

    /** A store that behaves like PostgresRunStore: save() needs a lease, saveSystem() does not. */
    static final class FencingStore implements RunStore {
        final Map<String, RunRecord> records = new LinkedHashMap<>();
        int fencedSaveAttempts = 0;
        int systemSaves = 0;

        void put(RunRecord record) {
            records.put(record.runId, record);
        }

        @Override
        public void save(RunRecord record) {
            fencedSaveAttempts++;
            throw new FencedRunException("Missing fencing token for run write: " + record.runId);
        }

        @Override
        public void saveSystem(RunRecord record) {
            systemSaves++;
            records.put(record.runId, record);
        }

        @Override
        public Optional<RunRecord> load(String runId) {
            return Optional.ofNullable(records.get(runId));
        }

        @Override
        public List<RunRecord> listAll() {
            return new ArrayList<>(records.values());
        }
    }

    private static RunRecord legacyRun(String runId) {
        RunRecord record = new RunRecord(runId, "a prompt that predates conversations");
        record.status = RunStatus.COMPLETED;
        record.startedAt = 1_700_000_000_000L;
        record.endedAt = record.startedAt + 1_000L;
        record.finalResponse = "done";
        return record;
    }

    @Test
    void migrationSurvivesAStoreThatFencesPlainSaves(@TempDir Path root) {
        FencingStore store = new FencingStore();
        RunRecord run = legacyRun("run-legacy-1");
        store.put(run);
        FileConversationStore conversations = new FileConversationStore(root.resolve("conversations"));
        WorkspaceManager workspaces = new WorkspaceManager(root.resolve("workspaces"));

        ConversationMigration.Result result = assertDoesNotThrow(
                () -> ConversationMigration.migrate(store, conversations, workspaces));

        assertEquals(0, store.fencedSaveAttempts, "the migration must not call the fenced save()");
        assertEquals(1, store.systemSaves, "the migrated run is written once, as a system write");
        assertEquals(1, result.conversationsCreated());
        assertEquals(1, result.runsScanned());
        RunRecord migrated = store.load("run-legacy-1").orElseThrow();
        assertNotNull(migrated.conversationId, "the run is now on a conversation");
        assertTrue(conversations.findByRunId("run-legacy-1").isPresent(), "the conversation holds its turn");
    }

    @Test
    void aRunThatAlreadyHasAConversationIsLeftAlone(@TempDir Path root) {
        FencingStore store = new FencingStore();
        RunRecord run = legacyRun("run-already-migrated");
        run.conversationId = "conversation-existing";
        store.put(run);
        FileConversationStore conversations = new FileConversationStore(root.resolve("conversations"));
        WorkspaceManager workspaces = new WorkspaceManager(root.resolve("workspaces"));

        ConversationMigration.Result result = ConversationMigration.migrate(store, conversations, workspaces);

        assertEquals(0, store.fencedSaveAttempts);
        assertEquals(0, store.systemSaves);
        assertEquals(0, result.conversationsCreated());
        assertEquals(1, result.runsScanned());
    }
}
