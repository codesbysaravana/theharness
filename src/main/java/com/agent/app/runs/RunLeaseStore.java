package com.agent.app.runs;

import java.time.Duration;

/**
 * Distributed exclusive lease provider returning strictly monotonic fencing tokens.
 *
 * A lease answers "who should work on this run right now" via an expiring TTL; the fencing token
 * answers "which write is still allowed to mutate Postgres" when a paused process wakes up late.
 */
public interface RunLeaseStore extends AutoCloseable {

    /**
     * Atomically acquires an exclusive lease for {@code runId} and returns a strictly increasing
     * fencing token ({@code > minEpochFloor}).
     *
     * @throws LeaseConflictException if another active worker currently holds the lease
     */
    long acquire(String runId, String instanceId, Duration ttl, long minEpochFloor);

    /**
     * Extends the lease TTL only if {@code instanceId} and {@code token} still own it and it has
     * not expired. Returns {@code false} if the lease expired or was stolen by a newer owner.
     */
    boolean renew(String runId, String instanceId, long token, Duration ttl);

    /**
     * Releases the lease only if {@code instanceId} and {@code token} still own it. A paused
     * worker waking up after expiry must never delete a newer worker's lease.
     */
    void release(String runId, String instanceId, long token);

    @Override
    default void close() {}
}
