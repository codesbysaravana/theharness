package com.agent.app.runs;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public interface RunStore {

    interface RunLock extends AutoCloseable {
        @Override
        void close();
    }

    void save(RunRecord record);

    default void appendEvent(String runId, RunRecord.TraceEvent event) {}

    Optional<RunRecord> load(String runId);

    default List<RunRecord> listAll() {
        return List.of();
    }

    /**
     * The newest runs first, the caller's own when {@code userId} is given, and no more than
     * {@code limit} of them (a null limit means all).
     *
     * This is what a list request wants: it asks for a page, so the store can stop as soon as it has
     * one. The default walks {@link #listAll()} and stops at the limit, which is right for a store
     * that holds nothing but memory; a store that keeps a file per run overrides it so a page of
     * twenty does not read every record on disk.
     */
    default List<RunRecord> listRecent(String userId, Integer limit) {
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        List<RunRecord> recent = new ArrayList<>();
        for (RunRecord record : listAll()) {
            if (userId != null && !userId.equals(record.userId)) {
                continue;
            }
            recent.add(record);
            if (limit != null && recent.size() >= limit) {
                break;
            }
        }
        return recent;
    }

    default RunLock acquireLock(String runId) {
        return () -> {};
    }
}
