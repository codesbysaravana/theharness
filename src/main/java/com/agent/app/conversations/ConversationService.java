package com.agent.app.conversations;

import com.agent.app.runs.RunStatus;

import java.time.Clock;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The only place that appends to a conversation. A turn append is a read, an add and a write, and
 * two runs in the same conversation can hit it at once, so the append holds a per-conversation lock
 * for the round trip through the store.
 *
 * The lock comes from the store, not from a map of this service's own: a store that keeps files
 * takes an OS file lock as well, so the second harness process over the same directory waits for the
 * first instead of reading the same record and writing it back with a turn missing.
 */
public final class ConversationService {

    private final ConversationStore store;
    private final Clock clock;

    public ConversationService(ConversationStore store) {
        this(store, Clock.systemUTC());
    }

    public ConversationService(ConversationStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public ConversationStore store() {
        return store;
    }

    public ConversationRecord create(String userId, String title) {
        long now = clock.millis();
        ConversationRecord record = new ConversationRecord(
                UUID.randomUUID().toString(),
                userId,
                ConversationRecord.titleFor(title),
                now
        );
        store.save(record);
        return record;
    }

    /**
     * Loads a conversation, refusing one that belongs to somebody else. A missing conversation is a
     * caller error (404), a foreign one is not the caller's to see (403).
     */
    public ConversationRecord require(String conversationId, String userId) {
        ConversationRecord record = store.load(ConversationRecord.validateConversationId(conversationId))
                .orElseThrow(() -> new NoSuchElementException("Conversation not found: " + conversationId));
        if (userId != null && record.userId != null && !userId.equals(record.userId)) {
            throw new SecurityException("Forbidden: conversation belongs to another user");
        }
        return record;
    }

    public Optional<ConversationRecord> forRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        return store.findByRunId(runId);
    }

    /**
     * The turns that came before {@code turnId}, oldest first, keeping only the ones that produced an
     * answer. A turn whose run failed has nothing to hand on, and an unfinished one is the turn being
     * run right now.
     */
    public List<Turn> priorTurns(String conversationId, String turnId) {
        if (conversationId == null) {
            return List.of();
        }
        ConversationRecord record = store.load(conversationId).orElse(null);
        if (record == null || record.turns == null) {
            return List.of();
        }
        List<Turn> prior = new java.util.ArrayList<>();
        for (Turn turn : record.turns) {
            if (turnId != null && turn.turnId().equals(turnId)) {
                break;
            }
            if (turn.status() == RunStatus.COMPLETED && turn.response() != null && !turn.response().isBlank()) {
                prior.add(turn);
            }
        }
        return prior;
    }

    public Turn startTurn(String conversationId, String runId, String prompt) {
        ConversationRecord.validateConversationId(conversationId);
        Turn turn = Turn.started(UUID.randomUUID().toString(), conversationId, runId, prompt, clock.millis());
        update(conversationId, record -> {
            record.turns.add(turn);
            record.updatedAt = clock.millis();
            return record;
        });
        return turn;
    }

    /**
     * Records what became of a turn. Safe to call twice for the same run: the turn is replaced, not
     * appended, so a cancel racing a completion leaves one turn either way.
     */
    public Optional<Turn> finishTurn(
            String conversationId,
            String turnId,
            RunStatus status,
            String response,
            String error
    ) {
        if (conversationId == null || turnId == null) {
            return Optional.empty();
        }
        final Turn[] finished = new Turn[1];
        update(conversationId, record -> {
            if (record.turns == null) {
                return record;
            }
            for (int i = 0; i < record.turns.size(); i++) {
                Turn existing = record.turns.get(i);
                if (existing.turnId().equals(turnId)) {
                    Turn replacement = existing.finished(status, response, error, clock.millis());
                    record.turns.set(i, replacement);
                    finished[0] = replacement;
                    record.updatedAt = clock.millis();
                    return record;
                }
            }
            return record;
        });
        return Optional.ofNullable(finished[0]);
    }

    private void update(String conversationId, java.util.function.UnaryOperator<ConversationRecord> change) {
        try (ConversationStore.ConversationLock ignored = store.acquireLock(conversationId)) {
            ConversationRecord record = store.load(conversationId)
                    .orElseThrow(() -> new NoSuchElementException("Conversation not found: " + conversationId));
            if (record.turns == null) {
                record.turns = new java.util.ArrayList<>();
            }
            store.save(change.apply(record));
        }
    }
}
