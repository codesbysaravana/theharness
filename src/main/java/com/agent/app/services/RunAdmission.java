package com.agent.app.services;

import com.agent.app.config.Config;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Who gets to run. A fixed number of slots, a bounded queue in front of them, and the refusal a
 * caller gets when there is neither a slot nor a place in the queue. A run that waits says how long
 * it waited, so its record can carry that.
 */
public final class RunAdmission {

    public static final int DEFAULT_RETRY_AFTER_SECONDS = 5;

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
    private final int maxConcurrentRuns;
    /** Runs allowed to wait for a slot, and how long. Set from Config; a test can change them. */
    private volatile int maxQueuedRuns;
    private volatile Duration queueWait;
    private final AtomicInteger queuedRuns = new AtomicInteger();
    private final Executor executor;

    public RunAdmission(int maxConcurrentRuns, Executor executor) {
        if (maxConcurrentRuns < 1) {
            throw new IllegalArgumentException("maxConcurrentRuns must be at least 1");
        }
        this.maxConcurrentRuns = maxConcurrentRuns;
        this.slots = new Semaphore(maxConcurrentRuns);
        this.maxQueuedRuns = Config.getMaxQueuedRuns();
        this.queueWait = Config.getRunQueueWait();
        this.executor = executor;
    }

    /** Runs waiting for a slot right now. */
    public int queueDepth() {
        return queuedRuns.get();
    }

    /** Runs holding a slot right now. */
    public int activeRuns() {
        return maxConcurrentRuns - slots.availablePermits();
    }

    public int maxConcurrentRuns() {
        return maxConcurrentRuns;
    }

    public int maxQueuedRuns() {
        return maxQueuedRuns;
    }

    /** For tests: how many runs may queue and for how long. */
    public void configureQueue(int maxQueued, Duration wait) {
        this.maxQueuedRuns = Math.max(0, maxQueued);
        this.queueWait = wait;
    }

    /**
     * Takes a slot, or queues for one. A caller that arrives while every slot is taken waits in
     * arrival order, up to the queue limit and the queue wait; past either it gets the same
     * CapacityException (a 429) it always did. A caller never jumps a queue that already exists.
     */
    public <T> CompletableFuture<T> submit(Work<T> work) {
        if (queuedRuns.get() == 0 && slots.tryAcquire()) {
            return runHoldingSlot(work, 0L);
        }
        if (maxQueuedRuns <= 0) {
            return CompletableFuture.failedFuture(new CapacityException(
                    DEFAULT_RETRY_AFTER_SECONDS,
                    "Too many concurrent runs in progress; retry shortly"
            ));
        }
        if (queuedRuns.incrementAndGet() > maxQueuedRuns) {
            queuedRuns.decrementAndGet();
            return CompletableFuture.failedFuture(new CapacityException(
                    DEFAULT_RETRY_AFTER_SECONDS,
                    "Run queue is full (" + maxQueuedRuns + " waiting); retry shortly"
            ));
        }
        long queuedAt = System.nanoTime();
        Duration wait = queueWait;
        try {
            return CompletableFuture.supplyAsync(() -> {
                boolean got;
                try {
                    got = slots.tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CompletionException(e);
                } finally {
                    queuedRuns.decrementAndGet();
                }
                if (!got) {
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
            return CompletableFuture.failedFuture(e);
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
        if (!slots.tryAcquire()) {
            throw new CapacityException(
                    DEFAULT_RETRY_AFTER_SECONDS,
                    "Too many concurrent runs in progress; retry shortly"
            );
        }
        return new Permit();
    }

    /** One held slot. Closing it is the only way it goes back, and closing twice gives nothing back. */
    public final class Permit implements AutoCloseable {
        private boolean released;

        @Override
        public void close() {
            if (!released) {
                released = true;
                slots.release();
            }
        }
    }
}
