package com.agent.app.runs;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A run store that keeps everything in this process: the default when nothing durable was asked for,
 * and what a test gets. Every read hands back a copy, so a caller holding a record cannot change what
 * the store has, and a run is locked for the length of the work that writes it.
 */
public final class InMemoryRunStore implements RunStore {

    private static final class LockEntry {
        final ReentrantLock lock = new ReentrantLock();
        int refs = 0;
    }

    private final Map<String, RunRecord> store = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LockEntry> locks = new ConcurrentHashMap<>();

    @Override
    public void save(RunRecord record) {
        LockEntry entry = pin(record.runId);
        entry.lock.lock();
        try {
            store.put(record.runId, record.copy());
        } finally {
            entry.lock.unlock();
            unpin(record.runId, entry);
        }
    }

    @Override
    public Optional<RunRecord> load(String runId) {
        LockEntry entry = pin(runId);
        entry.lock.lock();
        try {
            RunRecord stored = store.get(runId);
            return stored == null ? Optional.empty() : Optional.of(stored.copy());
        } finally {
            entry.lock.unlock();
            unpin(runId, entry);
        }
    }

    @Override
    public List<RunRecord> listAll() {
        List<RunRecord> all = new ArrayList<>(store.size());
        for (RunRecord stored : store.values()) {
            all.add(stored.copy());
        }
        return all;
    }

    @Override
    public RunLock acquireLock(String runId) {
        LockEntry entry = pin(runId);
        if (entry.lock.isHeldByCurrentThread() || !entry.lock.tryLock()) {
            unpin(runId, entry);
            throw new IllegalStateException("Run is already locked: " + runId);
        }
        return () -> {
            entry.lock.unlock();
            unpin(runId, entry);
        };
    }

    private LockEntry pin(String runId) {
        return locks.compute(runId, (k, existing) -> {
            LockEntry entry = existing != null ? existing : new LockEntry();
            entry.refs++;
            return entry;
        });
    }

    private void unpin(String runId, LockEntry entry) {
        locks.computeIfPresent(runId, (k, existing) -> {
            if (existing != entry) {
                return existing;
            }
            existing.refs--;
            return existing.refs == 0 ? null : existing;
        });
    }
}
