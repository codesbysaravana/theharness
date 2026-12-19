package com.agent.app.services;

import com.agent.app.config.Config;
import com.agent.app.metrics.HarnessMetrics;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Who gets to run. A fixed number of slots, a bounded queue in front of them, and the refusal a
 * caller gets when there is neither a slot nor a place in the queue. A run that waits says how long
 * it waited, so its record can carry that.
 *
 * <p>On top of the global cap there is a per-user one. The global cap protects the box; it does not
 * protect one user from another, because the first caller to arrive can hold every slot and everyone
 * else queues behind them. So a user may hold at most {@code maxRunsPerUser} runs in flight, and the
 * next one is refused with a 429 and a wait long enough to be useful, rather than a place in a queue
 * that only moves when that user's own runs finish.
 *
 * <p>Counting is in this process and in memory, deliberately. A run that a dead process left behind
 * is marked INTERRUPTED at startup and holds nothing here, because nothing here survived the restart:
 * there is no counter to leak and no cleanup step to get wrong. The trade is that a second harness
 * process would keep its000n counts, which is the same trade the global semaphore already makes.
 */
public final class RunAdmission {

    public static final int DEFAULT_RETRY_AFTER_SECONDS = 5;

    /**
     * What a caller at their own cap is told to wait. Longer than the global refusal's five seconds
     * on purpose: the slot they are waiting for is held by a run of their own, and a run takes
     * seconds to minutes, so five seconds would only invite a retry that fails again.
     */
    public static final int PER_USER_RETRY_AFTER_SECONDS = 30;

    /** A run that could not be admitted. The caller's answer is a 429 with this wait. */
    public static final class CapacityException extends RuntimeException {
        private final int retryAfterSeconds;

        public CapacityException(int retryAfterSeconds, String message) {
            super(message);
            this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        }

        public int retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    /** The work a slot is held for. {@code queuedMs} is how long it waited, 0 when it did not. */
    @FunctionalInterface
    public interface Work<T> {
        T run(long queuedMs) throws Exception;
    }

    private final Semaphore slots;
    /** Arrival order for the queue: ticket n-1 passes its turn to ticket n. */
    private final java.util.concurrent.atomic.AtomicLong tickets = new java.util.concurrent.atomic.AtomicLong();
    private final ConcurrentHashMap<Long, CompletableFuture<Void>> turns = new ConcurrentHashMap<>();
    private final int maxConcurrentRuns;
    private volatile int maxRunsPerUser;
    /** The run ids each user holds right now. Empty sets are dropped so the map cannot grow. */
    private final ConcurrentHashMap<String, Set<String>> runsByUser = new ConcurrentHashMap<>();
    /** Runs allowed to wait for a slot, and how long. Set from Config; a test can change them. */
    private volatile int maxQueuedRuns;
    private volatile Duration queueWait;
    private final Duration slotTtl;
    private final AtomicInteger queuedRuns = new AtomicInteger();
    private final Executor executor;
    private final AdmissionBackend backend;
    private final Clock clock;
    /**
     * Renews the slots of distributed runs while they work. A slot in Redis is a lease with a
     * deadline, and until now nothing extended it, so a run that outlived RUN_WALL_CLOCK_SECONDS plus
     * its grace quietly lost its place and the cluster admitted past MAX_CONCURRENT_RUNS. Two threads
     * rather than one so a slow renewal cannot hold up every other run's.
     */
    private static final ScheduledExecutorService SLOT_HEARTBEATS =
            Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "run-slot-heartbeat");
                t.setDaemon(true);
                return t;
            });

    public RunAdmission(int maxConcurrentRuns, Executor executor) {
        this(maxConcurrentRuns, Config.getMaxRunsPerUser(), executor, null, Config.getAdmissionSlotTtl(), Clock.systemUTC());
    }

    public RunAdmission(int maxConcurrentRuns, int maxRunsPerUser, Executor executor) {
        this(maxConcurrentRuns, maxRunsPerUser, executor, null, Config.getAdmissionSlotTtl(), Clock.systemUTC());
    }

    public RunAdmission(
            int maxConcurrentRuns,
            int maxRunsPerUser,
            Executor executor,
            AdmissionBackend backend,
            Duration slotTtl,
            Clock clock
    ) {
        if (maxConcurrentRuns < 1) {
            throw new IllegalArgumentException("maxConcurrentRuns must be at least 1");
        }
        if (maxRunsPerUser < 0) {
            throw new IllegalArgumentException("maxRunsPerUser must not be negative");
        }
        this.maxConcurrentRuns = maxConcurrentRuns;
        this.maxRunsPerUser = maxRunsPerUser;
        // Fair on purpose: a queued run is promised arrival order, and a non-fair semaphore lets a
        // later arrival take the permit that the head of the queue was waiting for.
        this.slots = new Semaphore(maxConcurrentRuns, true);
        this.maxQueuedRuns = Config.getMaxQueuedRuns();
        this.queueWait = Config.getRunQueueWait();
        this.slotTtl = slotTtl != null ? slotTtl : Config.getAdmissionSlotTtl();
        this.executor = executor;
        this.backend = backend;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Runs waiting for a slot right now. */
    public int queueDepth() {
        return backend != null ? backend.queueDepth() : queuedRuns.get();
    }

    /** Runs holding a slot right now. */
    public int activeRuns() {
        return backend != null ? backend.activeRuns() : (maxConcurrentRuns - slots.availablePermits());
    }

    public int maxConcurrentRuns() {
        return maxConcurrentRuns;
    }

    /** The per-user cap, 0 when there is none. */
    public int maxRunsPerUser() {
        return maxRunsPerUser;
    }

    /** Runs this user holds right now, queued ones included. */
    public int activeRunsFor(String userId) {
        if (backend != null) {
            return backend.activeRunsFor(userId);
        }
        Set<String> runs = userId == null ? null : runsByUser.get(userId);
        return runs == null ? 0 : runs.size();
    }

    public int maxQueuedRuns() {
        return maxQueuedRuns;
    }

    /** For tests: the per-user cap, 0 for none. */
    public void configurePerUserCap(int maxRunsPerUser) {
        this.maxRunsPerUser = Math.max(0, maxRunsPerUser);
    }

    /** For tests: how many runs may queue and for how long. */
    public void configureQueue(int maxQueued, Duration wait) {
        this.maxQueuedRuns = Math.max(0, maxQueued);
        this.queueWait = wait;
    }

    /** A run with no user attached: internal callers, and every test that does not care about this. */
    public <T> CompletableFuture<T> submit(Work<T> work) {
        return submit(null, null, work);
    }

    /**
     * Takes a slot for this user's run, or queues for one, or refuses. The per-user check comes first
     * so a caller already at their cap never occupies a place in the queue everyone shares.
     */
    public <T> CompletableFuture<T> submit(String userId, String runId, Work<T> work) {
        String key = keyOf(runId);
        if (backend != null) {
            return submitDistributed(userId, key, work);
        }
        CapacityException refused = takeUserSlot(userId, key);
        if (refused != null) {
            HarnessMetrics.runRejected("user_cap");
            return CompletableFuture.failedFuture(refused);
        }

        CompletableFuture<T> future;
        try {
            future = submitGlobal(work);
        } catch (RuntimeException | Error e) {
            releaseUserSlot(userId, key);
            throw e;
        }
        return future.whenComplete((result, error) -> releaseUserSlot(userId, key));
    }

    private <T> CompletableFuture<T> submitDistributed(String userId, String runId, Work<T> work) {
        long queuedAtMs = clock.millis();
        Duration wait = queueWait;
        long deadlineMs = queuedAtMs + Math.max(1L, wait.toMillis());
        AdmissionBackend.EnqueueState initial = backend.tryAcquireOrEnqueue(
                runId,
                userId,
                maxConcurrentRuns,
                maxQueuedRuns,
                maxRunsPerUser,
                slotTtl,
                deadlineMs,
                true
        );
        switch (initial) {
            case REJECTED_USER_CAP -> {
                HarnessMetrics.runRejected("user_cap");
                return CompletableFuture.failedFuture(userCapException());
            }
            case REJECTED_QUEUE_FULL -> {
                HarnessMetrics.runRejected("queue_full");
                return CompletableFuture.failedFuture(new CapacityException(
                        DEFAULT_RETRY_AFTER_SECONDS,
                        maxQueuedRuns <= 0
                                ? "Too many concurrent runs in progress; retry shortly"
                                : "Global run queue is full (" + maxQueuedRuns + " waiting); retry shortly"
                ));
            }
            case REJECTED_SLOTS_FULL -> {
                HarnessMetrics.runRejected("slots_full");
                return CompletableFuture.failedFuture(new CapacityException(
                        DEFAULT_RETRY_AFTER_SECONDS,
                        "Too many concurrent runs in progress; retry shortly"
                ));
            }
            case ADMITTED -> {
                try {
                    return CompletableFuture.supplyAsync(() -> {
                        AutoCloseable heartbeat = startSlotHeartbeat(runId, userId);
                        try {
                            return work.run(0L);
                        } catch (Exception e) {
                            throw new CompletionException(e);
                        } finally {
                            closeQuietly(heartbeat);
                            backend.release(runId, userId);
                        }
                    }, executor);
                } catch (RuntimeException | Error e) {
                    backend.release(runId, userId);
                    return CompletableFuture.failedFuture(e);
                }
            }
            case QUEUED -> {
                try {
                    return CompletableFuture.supplyAsync(() -> {
                        Semaphore wakeup = new Semaphore(0);
                        AutoCloseable sub = backend.onSlotFreed(wakeup::release);
                        boolean promoted = false;
                        try {
                            while (true) {
                                AdmissionBackend.WaitState state = backend.tryPromote(
                                        runId, userId, maxConcurrentRuns, slotTtl);
                                if (state == AdmissionBackend.WaitState.PROMOTED) {
                                    promoted = true;
                                    break;
                                }
                                if (state == AdmissionBackend.WaitState.TIMED_OUT || clock.millis() >= deadlineMs) {
                                    break;
                                }
                                long remaining = Math.max(1L, deadlineMs - clock.millis());
                                wakeup.tryAcquire(Math.min(100L, remaining), TimeUnit.MILLISECONDS);
                                wakeup.drainPermits();
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new CompletionException(e);
                        } finally {
                            try {
                                sub.close();
                            } catch (Exception ignored) {
                            }
                            if (!promoted) {
                                backend.release(runId, userId);
                            }
                        }
                        if (!promoted) {
                            HarnessMetrics.runRejected("queue_timeout");
                            throw new CompletionException(new CapacityException(
                                    DEFAULT_RETRY_AFTER_SECONDS,
                                    "Waited " + wait.toSeconds() + "s in the global run queue without a free slot; retry shortly"
                            ));
                        }
                        long waitedMs = Math.max(0L, clock.millis() - queuedAtMs);
                        AutoCloseable heartbeat = startSlotHeartbeat(runId, userId);
                        try {
                            return work.run(waitedMs);
                        } catch (Exception e) {
                            throw new CompletionException(e);
                        } finally {
                            closeQuietly(heartbeat);
                            backend.release(runId, userId);
                        }
                    }, executor);
                } catch (RuntimeException | Error e) {
                    backend.release(runId, userId);
                    return CompletableFuture.failedFuture(e);
                }
            }
        }
        return CompletableFuture.failedFuture(new IllegalStateException("Unexpected admission state: " + initial));
    }

    /**
     * Takes a slot, or queues for one. A caller that arrives while every slot is taken waits in
     * arrival order, up to the queue limit and the queue wait; past either it gets the same
     * CapacityException (a 429) it always did. A caller never jumps a queue that already exists.
     */
    private <T> CompletableFuture<T> submitGlobal(Work<T> work) {
        if (queuedRuns.get() == 0 && slots.tryAcquire()) {
            return runHoldingSlot(work, 0L);
        }
        if (maxQueuedRuns <= 0) {
            HarnessMetrics.runRejected("slots_full");
            return CompletableFuture.failedFuture(new CapacityException(
                    DEFAULT_RETRY_AFTER_SECONDS,
                    "Too many concurrent runs in progress; retry shortly"
            ));
        }
        if (queuedRuns.incrementAndGet() > maxQueuedRuns) {
            queuedRuns.decrementAndGet();
            HarnessMetrics.runRejected("queue_full");
            return CompletableFuture.failedFuture(new CapacityException(
                    DEFAULT_RETRY_AFTER_SECONDS,
                    "Run queue is full (" + maxQueuedRuns + " waiting); retry shortly"
            ));
        }
        long queuedAt = System.nanoTime();
        Duration wait = queueWait;
        // The queue is served in arrival order, so the wait starts when the run arrives rather than
        // when a slot frees: a run that has already waited its budget is refused, not handed a fresh
        // one because the runs ahead of it took their time.
        long deadlineNanos = queuedAt + wait.toNanos();
        long ticket = tickets.incrementAndGet();
        CompletableFuture<Void> previousTurn = ticket <= 1
                ? CompletableFuture.completedFuture(null)
                : turns.getOrDefault(ticket - 1, CompletableFuture.completedFuture(null));
        CompletableFuture<Void> myTurn = new CompletableFuture<>();
        turns.put(ticket, myTurn);
        try {
            return CompletableFuture.supplyAsync(() -> {
                awaitTurn(previousTurn);
                boolean got;
                try {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    got = remainingNanos > 0L && slots.tryAcquire(remainingNanos, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CompletionException(e);
                } finally {
                    queuedRuns.decrementAndGet();
                    // The next arrival may ask now. With a fair semaphore, grants follow this order.
                    turns.remove(ticket);
                    myTurn.complete(null);
                }
                if (!got) {
                    HarnessMetrics.runRejected("queue_timeout");
                    throw new CompletionException(new CapacityException(
                            DEFAULT_RETRY_AFTER_SECONDS,
                            "Waited " + wait.toSeconds() + "s in the run queue without a free slot; retry shortly"
                    ));
                }
                long queuedMs = (System.nanoTime() - queuedAt) / 1_000_000L;
                try {
                    return work.run(queuedMs);
                } catch (Exception e) {
                    throw new CompletionException(e);
                } finally {
                    slots.release();
                }
            }, executor);
        } catch (RuntimeException | Error e) {
            queuedRuns.decrementAndGet();
            // Nothing will run for this ticket, so the arrival behind it must not wait for it.
            turns.remove(ticket);
            myTurn.complete(null);
            return CompletableFuture.failedFuture(e);
        }
    }

    /** Waits for this run's turn to ask for a slot. A predecessor that never ran does not hold it up. */
    private static void awaitTurn(CompletableFuture<Void> previousTurn) {
        try {
            previousTurn.join();
        } catch (RuntimeException ignored) {
            // A predecessor that failed passes its turn on in its own finally; nothing to wait for.
        }
    }

    private <T> CompletableFuture<T> runHoldingSlot(Work<T> work, long queuedMs) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return work.run(queuedMs);
                } catch (Exception e) {
                    throw new CompletionException(e);
                } finally {
                    slots.release();
                }
            }, executor);
        } catch (RuntimeException | Error e) {
            slots.release();
            return CompletableFuture.failedFuture(e);
        }
    }

    /** Takes a slot for a caller that blocks on its run, or refuses with the same 429. */
    public Permit acquire() {
        return acquire(null, null);
    }

    /** The blocking form, with the per-user cap applied the same way. */
    public Permit acquire(String userId, String runId) {
        String key = keyOf(runId);
        if (backend != null) {
            AdmissionBackend.EnqueueState state = backend.tryAcquireOrEnqueue(
                    key, userId, maxConcurrentRuns, maxQueuedRuns, maxRunsPerUser, slotTtl, 0L, false);
            if (state == AdmissionBackend.EnqueueState.REJECTED_USER_CAP) {
                HarnessMetrics.runRejected("user_cap");
                throw userCapException();
            }
            if (state != AdmissionBackend.EnqueueState.ADMITTED) {
                HarnessMetrics.runRejected("slots_full");
                throw new CapacityException(
                        DEFAULT_RETRY_AFTER_SECONDS,
                        "Too many concurrent runs in progress; retry shortly"
                );
            }
            return new Permit(userId, key, startSlotHeartbeat(key, userId));
        }
        CapacityException refused = takeUserSlot(userId, key);
        if (refused != null) {
            HarnessMetrics.runRejected("user_cap");
            throw refused;
        }
        if (!slots.tryAcquire()) {
            releaseUserSlot(userId, key);
            HarnessMetrics.runRejected("slots_full");
            throw new CapacityException(
                    DEFAULT_RETRY_AFTER_SECONDS,
                    "Too many concurrent runs in progress; retry shortly"
            );
        }
        return new Permit(userId, key, null);
    }

    /** One held slot. Closing it is the only way it goes back, and closing twice gives nothing back. */
    public final class Permit implements AutoCloseable {
        private final String userId;
        private final String runId;
        private final AutoCloseable heartbeat;
        private boolean released;

        private Permit(String userId, String runId, AutoCloseable heartbeat) {
            this.userId = userId;
            this.runId = runId;
            this.heartbeat = heartbeat;
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                closeQuietly(heartbeat);
                if (backend != null) {
                    backend.release(runId, userId);
                } else {
                    slots.release();
                    releaseUserSlot(userId, runId);
                }
            }
        }
    }

    private CapacityException userCapException() {
        return new CapacityException(
                PER_USER_RETRY_AFTER_SECONDS,
                "You already have " + maxRunsPerUser + " runs in flight (MAX_RUNS_PER_USER); "
                        + "wait for one to finish and retry"
        );
    }

    /**
     * Adds this run to the user's set, or says why it cannot. A user with no id (an internal caller)
     * and a cap of 0 are both unlimited.
     */
    private CapacityException takeUserSlot(String userId, String runId) {
        if (userId == null || userId.isBlank() || maxRunsPerUser < 1) {
            return null;
        }
        Set<String> runs = runsByUser.computeIfAbsent(userId, id -> ConcurrentHashMap.newKeySet());
        runs.add(runId);
        if (runs.size() > maxRunsPerUser) {
            runs.remove(runId);
            dropIfEmpty(userId, runs);
            return new CapacityException(
                    PER_USER_RETRY_AFTER_SECONDS,
                    "You already have " + maxRunsPerUser + " runs in flight (MAX_RUNS_PER_USER); "
                            + "wait for one to finish and retry"
            );
        }
        return null;
    }

    /** Gives this run back. Removing an id that is not there is a no-op, so a double release is safe. */
    private void releaseUserSlot(String userId, String runId) {
        if (userId == null || userId.isBlank() || runId == null) {
            return;
        }
        Set<String> runs = runsByUser.get(userId);
        if (runs == null) {
            return;
        }
        runs.remove(runId);
        dropIfEmpty(userId, runs);
    }

    private void dropIfEmpty(String userId, Set<String> runs) {
        if (runs.isEmpty()) {
            runsByUser.remove(userId, runs);
        }
    }

    /**
     * Keeps a distributed run's slot alive for as long as it works. Renews at a third of the deadline,
     * so two renewals can be lost before the slot is. A slot that is already gone is reported once and
     * stops being renewed: the run itself is still allowed to finish, because losing the slot does not
     * make its work wrong, only its accounting.
     */
    private AutoCloseable startSlotHeartbeat(String runId, String userId) {
        if (backend == null || runId == null || runId.isBlank()) {
            return null;
        }
        long periodMs = Math.max(1_000L, slotTtl.toMillis() / 3L);
        ScheduledFuture<?> future = SLOT_HEARTBEATS.scheduleAtFixedRate(() -> {
            try {
                if (!backend.renew(runId, userId, slotTtl)) {
                    System.err.println("Admission slot for run " + runId
                            + " expired while the run was still going; the cluster may admit past its cap");
                    throw new SlotLostException();
                }
            } catch (SlotLostException lost) {
                throw lost;
            } catch (RuntimeException e) {
                System.err.println("Admission slot renewal failed for run " + runId + ": " + e.getMessage());
            }
        }, periodMs, periodMs, TimeUnit.MILLISECONDS);
        return () -> future.cancel(false);
    }

    /** Thrown inside the renewal task to stop the schedule without a stack trace. */
    private static final class SlotLostException extends RuntimeException {
        SlotLostException() {
            super(null, null, false, false);
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }

    private static String keyOf(String runId) {
        return runId != null && !runId.isBlank() ? runId : UUID.randomUUID().toString();
    }
}
