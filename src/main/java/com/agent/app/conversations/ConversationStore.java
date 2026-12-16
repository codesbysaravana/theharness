package com.agent.app.conversations;

import java.util.List;
import java.util.Optional;

/**
 * Persistence for conversations. Implementations only read and write whole records; the
 * read-modify-write that appends a turn lives in {@link ConversationService}, so there is one place
 * that decides what an append means.
 */
public interface ConversationStore {

    void save(ConversationRecord record);

    Optional<ConversationRecord> load(String conversationId);

    default List<ConversationRecord> listAll() {
        return List.of();
    }
}
