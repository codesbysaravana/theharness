package com.agent.app.conversations;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Persistence for conversations. Implementations only read and write whole records; the
 * read-modify-write that appends a turn lives in {@link ConversationService}, so there is one place
 * that decides what an append means.
 */
public interface ConversationStore {

    interface ConversationLock extends AutoCloseable {
        @Override
        void close();
    }

    void save(ConversationRecord record);

    Optional<ConversationRecord> load(String conversationId);

    default List<ConversationRecord> listAll() {
        return List.of();
    }

    /**
     * The conversation that holds a turn for this run.
     *
     * The default reads every conversation, which is one full pass per lookup. A store that keeps a
     * file per conversation overrides it with an index, so a run that is asked for repeatedly is one
     * load rather than a scan of the directory.
     */
    default Optional<ConversationRecord> findByRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        for (ConversationRecord record : listAll()) {
            if (record.turnForRun(runId) != null) {
                return Optional.of(record);
            }
        }
        return Optional.empty();
    }

    /**
     * The most recently updated conversations, the caller's own when {@code userId} is given, and no
     * more than {@code limit} of them (a null limit means all). A conversation with no owner stays
     * visible to everybody, the same as {@link #listAll()}.
     *
     * The default walks {@link #listAll()} and stops at the limit; a store that keeps files overrides
     * it so a page does not read the whole directory.
     */
    default List<ConversationRecord> listRecent(String userId, Integer limit) {
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        List<ConversationRecord> recent = new ArrayList<>();
        for (ConversationRecord record : listAll()) {
            if (visibleTo(record, userId)) {
                recent.add(record);
                if (limit != null && recent.size() >= limit) {
                    break;
                }
            }
        }
        return recent;
    }

    /**
     * Holds a conversation for the length of a read-modify-write, so two appends cannot both read the
     * same record and write it back with one turn missing.
     *
     * The default is a no-op: a store that lives in this process is serialised by whoever owns it. A
     * store that keeps files takes a lock the other harness processes on the same directory see too,
     * because a deploy that overlaps the old process is two writers over one set of files.
     */
    default ConversationLock acquireLock(String conversationId) {
        return () -> {};
    }

    /** An unowned conversation was started before sign-in was enforced and stays visible. */
    static boolean visibleTo(ConversationRecord record, String userId) {
        if (userId == null || record.userId == null) {
            return true;
        }
        return userId.equals(record.userId);
    }
}
