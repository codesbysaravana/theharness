package com.agent.app.conversations;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps conversations in memory. Used by tests and by any construction of the service that has not
 * been given a durable store, so nothing has to touch the filesystem to run a prompt.
 */
public class InMemoryConversationStore implements ConversationStore {

    private final ConcurrentHashMap<String, ConversationRecord> records = new ConcurrentHashMap<>();

    @Override
    public void save(ConversationRecord record) {
        records.put(record.conversationId, copyOf(record));
    }

    @Override
    public Optional<ConversationRecord> load(String conversationId) {
        ConversationRecord record = records.get(conversationId);
        return record == null ? Optional.empty() : Optional.of(copyOf(record));
    }

    @Override
    public List<ConversationRecord> listAll() {
        List<ConversationRecord> copies = new ArrayList<>();
        for (ConversationRecord record : records.values()) {
            copies.add(copyOf(record));
        }
        copies.sort(Comparator.comparingLong((ConversationRecord record) -> record.updatedAt)
                .reversed()
                .thenComparing(record -> record.conversationId));
        return copies;
    }

    private static ConversationRecord copyOf(ConversationRecord source) {
        ConversationRecord copy = new ConversationRecord();
        copy.conversationId = source.conversationId;
        copy.userId = source.userId;
        copy.title = source.title;
        copy.createdAt = source.createdAt;
        copy.updatedAt = source.updatedAt;
        copy.turns = source.turns == null ? new ArrayList<>() : new ArrayList<>(source.turns);
        return copy;
    }
}
