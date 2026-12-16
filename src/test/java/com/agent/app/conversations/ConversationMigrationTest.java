package com.agent.app.conversations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.workspace.WorkspaceManager;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConversationMigrationTest {

    @TempDir
    Path tempDir;

    @Test
    void givesALegacyRunAConversationAndMovesItsWorkspaceUnderIt() throws Exception {
        Path runsDir = tempDir.resolve("runs");
        Path workspacesRoot = tempDir.resolve("workspaces");
        FileRunStore runStore = new FileRunStore(runsDir);
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        WorkspaceManager workspaces = new WorkspaceManager(workspacesRoot);

        RunRecord legacy = new RunRecord("run-legacy", "build a thing\nwith tests");
        legacy.userId = "user-1";
        legacy.status = RunStatus.COMPLETED;
        legacy.finalResponse = "all green";
        legacy.startedAt = 1_000L;
        legacy.endedAt = 5_000L;
        runStore.save(legacy);
        Path oldWorkspace = workspaces.ensureWorkspace("run-legacy");
        Files.writeString(oldWorkspace.resolve("app.py"), "print('hi')\n");

        ConversationMigration.Result result =
                ConversationMigration.migrate(runStore, conversationStore, workspaces);

        assertEquals(1, result.conversationsCreated());
        assertEquals(1, result.workspacesMoved());

        RunRecord migrated = runStore.load("run-legacy").orElseThrow();
        assertNotNull(migrated.conversationId, "the run must now belong to a conversation");
        assertNotNull(migrated.turnId);

        ConversationRecord conversation = conversationStore.load(migrated.conversationId).orElseThrow();
        assertEquals("user-1", conversation.userId);
        assertEquals("build a thing", conversation.title);
        assertEquals(1, conversation.turns.size());
        Turn turn = conversation.turns.get(0);
        assertEquals(migrated.turnId, turn.turnId());
        assertEquals("run-legacy", turn.runId());
        assertEquals("build a thing\nwith tests", turn.prompt());
        assertEquals(RunStatus.COMPLETED, turn.status());
        assertEquals("all green", turn.response());

        Path newWorkspace = workspaces.workspaceForConversation(migrated.conversationId);
        assertTrue(Files.exists(newWorkspace.resolve("app.py")), "the files a run made must move with it");
        assertTrue(Files.notExists(oldWorkspace), "the old per-run directory must not be left behind");
    }

    @Test
    void aSecondPassChangesNothing() throws Exception {
        FileRunStore runStore = new FileRunStore(tempDir.resolve("runs"));
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));

        runStore.save(new RunRecord("run-a", "one"));
        workspaces.ensureWorkspace("run-a");
        ConversationMigration.migrate(runStore, conversationStore, workspaces);
        String conversationId = runStore.load("run-a").orElseThrow().conversationId;

        ConversationMigration.Result second = ConversationMigration.migrate(runStore, conversationStore, workspaces);

        assertEquals(0, second.conversationsCreated());
        assertEquals(0, second.workspacesMoved());
        assertEquals(conversationId, runStore.load("run-a").orElseThrow().conversationId);
        assertEquals(1, conversationStore.listAll().size());
    }

    @Test
    void aRunThatAlreadyHasAConversationIsLeftAlone() throws Exception {
        FileRunStore runStore = new FileRunStore(tempDir.resolve("runs"));
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));

        ConversationService conversations = new ConversationService(conversationStore);
        ConversationRecord existing = conversations.create("user-1", "already here");
        Turn turn = conversations.startTurn(existing.conversationId, "run-b", "already here");

        RunRecord record = new RunRecord("run-b", "already here");
        record.conversationId = existing.conversationId;
        record.turnId = turn.turnId();
        runStore.save(record);

        ConversationMigration.Result result =
                ConversationMigration.migrate(runStore, conversationStore, workspaces);

        assertEquals(0, result.conversationsCreated());
        assertEquals(1, result.runsScanned());
        assertEquals(existing.conversationId, runStore.load("run-b").orElseThrow().conversationId);
        assertEquals(1, conversationStore.listAll().size());
    }

    @Test
    void aRunWithNoWorkspaceStillGetsAConversation() {
        FileRunStore runStore = new FileRunStore(tempDir.resolve("runs"));
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));

        runStore.save(new RunRecord("run-no-workspace", "nothing ran"));

        ConversationMigration.Result result =
                ConversationMigration.migrate(runStore, conversationStore, workspaces);

        assertEquals(1, result.conversationsCreated());
        assertEquals(0, result.workspacesMoved());
        assertNotNull(runStore.load("run-no-workspace").orElseThrow().conversationId);
    }

    @Test
    void anExistingConversationWorkspaceIsNeverOverwritten() throws Exception {
        FileRunStore runStore = new FileRunStore(tempDir.resolve("runs"));
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));

        RunRecord record = new RunRecord("run-c", "first");
        record.startedAt = 10L;
        runStore.save(record);
        Path oldWorkspace = workspaces.ensureWorkspace("run-c");
        Files.writeString(oldWorkspace.resolve("old.txt"), "old");

        // Pretend an interrupted migration already created the conversation but not the move.
        ConversationRecord half = new ConversationRecord("conv-half", "user-1", "first", 10L);
        half.turns.add(Turn.started("turn-half", "conv-half", "run-c", "first", 10L));
        conversationStore.save(half);
        Path takenWorkspace = workspaces.ensureConversationWorkspace("conv-half");
        Files.writeString(takenWorkspace.resolve("new.txt"), "new");

        ConversationMigration.Result result =
                ConversationMigration.migrate(runStore, conversationStore, workspaces);

        assertEquals(0, result.conversationsCreated(), "the interrupted conversation is reused, not duplicated");
        assertEquals(0, result.workspacesMoved());
        assertEquals("conv-half", runStore.load("run-c").orElseThrow().conversationId);
        assertEquals("turn-half", runStore.load("run-c").orElseThrow().turnId);
        assertEquals("new", Files.readString(takenWorkspace.resolve("new.txt")));
        assertTrue(Files.exists(oldWorkspace.resolve("old.txt")), "the old directory is left where it is");
    }
}
