package com.agent.app.conversations;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Keeps conversations in memory. Used by tests and by any construction of the service that has not
 * been given a durable store, so nothing has to touch the filesystem to run a prompt.
 */
public class InMemoryConversationStore implements ConversationStore {

    private static final class LockEntry {
        final ReentrantLock lock = new ReentrantLock();
        int refs = 0;
    }

    private final ConcurrentHashMap<String, ConversationRecord> records = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LockEntry> locks = new ConcurrentHashMap<>();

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

    /** The same lock the file store takes, minus the file: one entry per conversation in flight. */
    @Override
    public ConversationLock acquireLock(String conversationId) {
        LockEntry entry = pin(conversationId);
        entry.lock.lock();
        return () -> {
            try {
                entry.lock.unlock();
            } finally {
                unpin(conversationId, entry);
            }
        };
    }

    /** How many conversations are being held; a test asserts it empties when the work is done. */
    int activeLockCount() {
        return locks.size();
    }

    private LockEntry pin(String conversationId) {
        return locks.compute(conversationId, (key, existing) -> {
            LockEntry entry = existing != null ? existing : new LockEntry();
            entry.refs++;
            return entry;
        });
    }

    private void unpin(String conversationId, LockEntry entry) {
        locks.computeIfPresent(conversationId, (key, existing) -> {
            if (existing != entry) {
                return existing;
            }
            existing.refs--;
            return existing.refs == 0 ? null : existing;
        });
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
