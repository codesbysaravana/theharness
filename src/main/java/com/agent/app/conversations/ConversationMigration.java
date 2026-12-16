package com.agent.app.conversations;

import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStore;
import com.agent.app.workspace.WorkspaceManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Moves runs made before conversations existed onto the new shape: every run without a conversation
 * gets one, with a single turn, and its {@code workspaces/<runId>} directory moves to
 * {@code workspaces/conversations/<conversationId>}.
 *
 * Runs are migrated oldest first so the conversation list reads the way the history happened.
 * Re-running it is a no-op for a run that already has a conversation, and a run whose migration was
 * interrupted is picked up by its turn's run id rather than starting a second conversation.
 */
public final class ConversationMigration {

    public record Result(int conversationsCreated, int workspacesMoved, int runsScanned) {
        public boolean changedAnything() {
            return conversationsCreated > 0 || workspacesMoved > 0;
        }
    }

    private ConversationMigration() {}

    public static Result migrate(
            RunStore runStore,
            ConversationStore conversationStore,
            WorkspaceManager workspaces
    ) {
        if (runStore == null || conversationStore == null || workspaces == null) {
            return new Result(0, 0, 0);
        }
        List<RunRecord> runs = runStore.listAll();
        runs.sort(java.util.Comparator.comparingLong((RunRecord run) -> run.startedAt)
                .thenComparing(run -> run.runId));

        int created = 0;
        int moved = 0;
        int scanned = 0;
        for (RunRecord run : runs) {
            scanned++;
            if (run.conversationId != null && !run.conversationId.isBlank()) {
                continue;
            }
            Optional<ConversationRecord> existing = findByRunId(conversationStore, run.runId);
            ConversationRecord conversation;
            Turn turn;
            if (existing.isPresent()) {
                conversation = existing.get();
                turn = conversation.turnForRun(run.runId);
                if (turn == null) {
                    turn = new Turn(
                            UUID.randomUUID().toString(),
                            conversation.conversationId,
                            run.runId,
                            run.prompt,
                            run.status,
                            run.finalResponse,
                            run.error,
                            run.startedAt,
                            run.endedAt
                    );
                    conversation.turns.add(turn);
                    conversationStore.save(conversation);
                }
            } else {
                conversation = new ConversationRecord(
                        UUID.randomUUID().toString(),
                        run.userId,
                        ConversationRecord.titleFor(run.prompt),
                        run.startedAt
                );
                turn = new Turn(
                        UUID.randomUUID().toString(),
                        conversation.conversationId,
                        run.runId,
                        run.prompt,
                        run.status,
                        run.finalResponse,
                        run.error,
                        run.startedAt,
                        run.endedAt
                );
                conversation.turns.add(turn);
                conversation.updatedAt = run.endedAt != null ? run.endedAt : run.startedAt;
                conversationStore.save(conversation);
                created++;
            }

            if (moveWorkspace(workspaces, run.runId, conversation.conversationId)) {
                moved++;
            }

            run.conversationId = conversation.conversationId;
            run.turnId = turn.turnId();
            runStore.save(run);
        }
        return new Result(created, moved, scanned);
    }

    private static Optional<ConversationRecord> findByRunId(ConversationStore store, String runId) {
        for (ConversationRecord record : store.listAll()) {
            if (record.turns == null) {
                continue;
            }
            for (Turn turn : record.turns) {
                if (runId.equals(turn.runId())) {
                    return Optional.of(record);
                }
            }
        }
        return Optional.empty();
    }

    private static boolean moveWorkspace(WorkspaceManager workspaces, String runId, String conversationId) {
        Path from = workspaces.workspaceFor(runId);
        Path to = workspaces.workspaceForConversation(conversationId);
        if (!Files.isDirectory(from)) {
            return false;
        }
        if (Files.exists(to)) {
            System.err.println("Leaving " + from + " alone: " + to + " already exists");
            return false;
        }
        try {
            Files.createDirectories(to.getParent());
            Files.move(from, to);
            return true;
        } catch (IOException e) {
            System.err.println("Could not move workspace " + from + " to " + to + ": " + e.getMessage());
            return false;
        }
    }
}
