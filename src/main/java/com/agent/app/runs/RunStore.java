package com.agent.app.runs;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public interface RunStore {

    interface RunLock extends AutoCloseable {
        default long fencingToken() {
            return 0L;
        }

        default void onLeaseLost(Runnable listener) {}

        @Override
        void close();
    }

    /** An event paired with its monotonic change-stream cursor ({@code rev} in Postgres). */
    record CursorEvent(long cursor, RunRecord.TraceEvent event) {}

    /** A run snapshot or replay slice paired with the latest committed cursor for SSE {@code id:}. */
    record ReplaySlice(RunRecord record, long latestCursor, List<CursorEvent> events) {}

    void save(RunRecord record);

    /**
     * Writes a record that no worker owns: startup repair, the legacy-run migration, anything the
     * harness does on its own behalf. A store that fences its writes still accepts this one, because
     * there is no lease to hold and no epoch to be fenced by. A store that does not fence ignores the
     * difference between the two.
     */
    default void saveSystem(RunRecord record) {
        save(record);
    }

    default long saveWithCursor(RunRecord record) {
        save(record);
        return 0L;
    }

    default long saveWithCursor(RunRecord record, long fencingToken) {
        return saveWithCursor(record);
    }

    default void appendEvent(String runId, RunRecord.TraceEvent event) {}

    default long appendEventWithCursor(String runId, RunRecord.TraceEvent event) {
        appendEvent(runId, event);
        return 0L;
    }

    default long appendEventWithCursor(String runId, RunRecord.TraceEvent event, long fencingToken) {
        return appendEventWithCursor(runId, event);
    }

    default void requestCancel(String runId, long nowMillis) {}

    /**
     * Clears a cancel request once a worker has taken the run back. Only a store that records the
     * request has anything to clear; the token is the worker's own, so a stale worker cannot clear
     * another one's.
     */
    default void clearCancelRequest(String runId, long fencingToken) {}

    default boolean isCancelRequested(String runId) {
        return false;
    }

    Optional<RunRecord> load(String runId);

    default Optional<ReplaySlice> loadReplay(String runId, Long afterCursor) {
        Optional<RunRecord> loaded = load(runId);
        if (loaded.isEmpty()) {
            return Optional.empty();
        }
        RunRecord record = loaded.get();
        List<RunRecord.TraceEvent> all = record.events != null ? record.events : List.of();
        long after = afterCursor != null ? Math.max(0L, afterCursor) : 0L;
        List<CursorEvent> slice = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            long cursor = i + 1L;
            if (afterCursor == null || cursor > after) {
                slice.add(new CursorEvent(cursor, all.get(i)));
            }
        }
        long latest = Math.max(after, all.size());
        return Optional.of(new ReplaySlice(record, latest, slice));
    }

    default List<RunRecord> listAll() {
        return List.of();
    }

    /**
     * The runs that have not finished yet. A reaper, a startup sweep or a prune only ever wants
     * these, and a store with a table behind it should answer without reading every run ever made.
     */
    default List<RunRecord> listActive() {
        List<RunRecord> active = new ArrayList<>();
        for (RunRecord record : listAll()) {
            if (record.status == RunStatus.IN_PROGRESS || record.status == RunStatus.RUNNING) {
                active.add(record);
            }
        }
        return active;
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

    /**
     * The newest runs that failed, the caller's own when {@code userId} is given, and no more than
     * {@code limit} of them (a null limit means all). The errors view reads this; a store with a
     * table behind it answers it without reading every run ever made.
     */
    default List<RunRecord> listRecentFailures(String userId, Integer limit) {
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        List<RunRecord> failures = new ArrayList<>();
        for (RunRecord record : listRecent(userId, null)) {
            if (record.status == RunStatus.FAILED || record.failure != null) {
                failures.add(record);
                if (limit != null && failures.size() >= limit) {
                    break;
                }
            }
        }
        return failures;
    }

    default RunLock acquireLock(String runId) {
        return () -> {};
    }
}
