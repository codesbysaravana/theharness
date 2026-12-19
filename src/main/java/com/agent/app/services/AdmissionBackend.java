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

    void release(String runId, String userId);

    int activeRuns();

    int queueDepth();

    int activeRunsFor(String userId);

    @Override
    default void close() {}
}
