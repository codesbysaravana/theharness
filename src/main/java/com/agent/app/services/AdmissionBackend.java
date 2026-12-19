package com.agent.app.services;

import java.time.Duration;

/**
 * Distributed or local admission state backing {@link RunAdmission}.
 *
 * Enforces a global concurrency cap, a bounded FIFO queue in front of it, and per-user limits
 * across instances, returning clear 429 backpressure rejections when saturated.
 */
public interface AdmissionBackend extends AutoCloseable {

    enum EnqueueState {
        ADMITTED,
        QUEUED,
        REJECTED_USER_CAP,
        REJECTED_QUEUE_FULL,
        REJECTED_SLOTS_FULL
    }

    enum WaitState {
        PROMOTED,
        WAITING,
        TIMED_OUT
    }

    EnqueueState tryAcquireOrEnqueue(
            String runId,
            String userId,
            int maxConcurrentRuns,
            int maxQueuedRuns,
            int maxRunsPerUser,
            Duration slotTtl,
            long queueDeadlineMs,
            boolean allowQueue
    );

    WaitState tryPromote(
            String runId,
            String userId,
            int maxConcurrentRuns,
            Duration slotTtl
    );

    /** Registers a callback invoked whenever another worker frees a slot (optional optimization). */
    default AutoCloseable onSlotFreed(Runnable listener) {
        return () -> {};
    }

    /**
     * Extends the slot this run holds. A slot is a lease with a deadline, so a run that outlives that
     * deadline has to say it is still alive, or the cluster admits past its cap while the run is still
     * working. Returns false when the slot is gone, which means another run may already have taken it.
     */
    default boolean renew(String runId, String userId, Duration slotTtl) {
        return true;
    }

    void release(String runId, String userId);

    int activeRuns();

    int queueDepth();

    int activeRunsFor(String userId);

    @Override
    default void close() {}
}
