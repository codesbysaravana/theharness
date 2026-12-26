package com.agent.app.metrics;

import java.time.Duration;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.github.benmanes.caffeine.cache.stats.CacheStats;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;

/**
 * The numbers this service is judged on, recorded on the global registry.
 *
 * <p>Every method is safe to call when nothing is scraping: Micrometer's global registry is a
 * composite with no member until {@link com.agent.app.MetricsServer#start()} adds the Prometheus one,
 * and a meter registered into an empty composite costs a map lookup. That is why a test can run a
 * whole run with no metrics endpoint in sight.
 *
 * <p>Naming follows the Prometheus conventions Micrometer applies: a dot-separated name becomes
 * underscores, {@code .total} is added to counters, and timers are exported in seconds as
 * {@code <name>_seconds} with {@code _count} and {@code _sum}. Durations are recorded as seconds,
 * never milliseconds, so a panel does not need to know which unit a name is in.
 */
public final class HarnessMetrics {

    /** Runs admitted, before any work. */
    public static final String RUNS_STARTED = "harness.runs.started";
    /** How long an admitted run held a slot, tagged by how it ended. Its count is the completed/failed/cancelled total. */
    public static final String RUN_DURATION = "harness.runs.duration";
    /** Runs holding a slot right now. */
    public static final String RUNS_ACTIVE = "harness.runs.active";
    /** Runs waiting for a slot right now. */
    public static final String RUN_QUEUE_DEPTH = "harness.runs.queue.depth";
    /** How long an admitted run waited for its slot before it started. */
    public static final String RUN_ADMISSION_WAIT = "harness.runs.admission.wait";
    /** Time from "this run needs a container" to "the container is ready", creation or wake-up included. */
    public static final String SANDBOX_STARTUP = "harness.sandbox.startup";
    /** Acquisition attempts rejected because another live worker currently holds the run lease. */
    public static final String RUN_LEASE_CONFLICTS = "harness.runs.lease.conflicts";
    /** Writes or renewals rejected because a stale worker's fencing token was superseded. */
    public static final String RUN_FENCED = "harness.runs.fenced";
    /** Runs rejected by admission backpressure (user cap, queue full, queue timeout, slots full). */
    public static final String RUN_REJECTED = "harness.runs.rejected";
    /** Model API responses the provider asked us to retry (429, 500, 502, 503), tagged by status. */
    public static final String MODEL_RETRIES = "harness.model.retries";
    /** Redis pub/sub publishes that failed, so cross-instance streaming went quiet. */
    public static final String REDIS_PUBLISH_FAILURES = "harness.redis.publish.failures";
    /** Every HTTP request, tagged by method, route template and status. */
    public static final String HTTP_REQUESTS = "http.server.requests";

    /** Clone mirror cache lookups answered without cloning. */
    public static final String REPO_CACHE_HITS = "harness.repo.cache.hits";
    /** Clone mirror cache lookups that had to build or refresh a mirror. */
    public static final String REPO_CACHE_MISSES = "harness.repo.cache.misses";
    /** Mirrors dropped to stay inside the disk budget. */
    public static final String REPO_CACHE_EVICTIONS = "harness.repo.cache.evictions";
    /** Hits divided by lookups, as a fraction. */
    public static final String REPO_CACHE_HIT_RATE = "harness.repo.cache.hit.rate";
    /** Bytes of mirror the cache is holding right now. */
    public static final String REPO_CACHE_WEIGHT = "harness.repo.cache.weight.bytes";
    /** Mirrors the cache is holding right now. */
    public static final String REPO_CACHE_ENTRIES = "harness.repo.cache.entries";

    /** The outcome tag values, kept in step with {@code RunStatus} where they overlap. */
    public static final String OUTCOME_COMPLETED = "completed";
    public static final String OUTCOME_FAILED = "failed";
    public static final String OUTCOME_CANCELLED = "cancelled";
    public static final String OUTCOME_INTERRUPTED = "interrupted";

    private HarnessMetrics() {}

    /**
     * A publish to the Redis bridge failed. It is counted because nothing else shows it: the local
     * watchers still get their updates, so the only symptom is another instance's stream going quiet.
     */
    public static void redisPublishFailed() {
        Counter.builder(REDIS_PUBLISH_FAILURES)
                .description("Redis pub/sub publishes that failed")
                .register(Metrics.globalRegistry)
                .increment();
    }

    public static void runStarted() {
        Counter.builder(RUNS_STARTED)
                .description("Runs admitted for execution")
                .register(Metrics.globalRegistry)
                .increment();
    }

    /**
     * A run reached a terminal state. Its count is how many runs ended that way, so one counter for
     * each of completed, failed, cancelled and interrupted is a query on the outcome tag rather than
     * four meters that can drift apart.
     */
    public static void runFinished(String outcome, Duration duration) {
        Timer.builder(RUN_DURATION)
                .description("How long a run held a slot, by outcome")
                .tag("outcome", outcome)
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(Metrics.globalRegistry)
                .record(duration != null && !duration.isNegative() ? duration : Duration.ZERO);
    }

    /** How long a run sat in the queue before a slot was free. Zero for a run that started at once. */
    public static void admissionWait(Duration waited) {
        Timer.builder(RUN_ADMISSION_WAIT)
                .description("How long an admitted run waited for a free slot")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(Metrics.globalRegistry)
                .record(waited != null && !waited.isNegative() ? waited : Duration.ZERO);
    }

    public static void sandboxStartup(Duration took) {
        Timer.builder(SANDBOX_STARTUP)
                .description("Time to have a sandbox container ready for a run")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(Metrics.globalRegistry)
                .record(took != null && !took.isNegative() ? took : Duration.ZERO);
    }

    public static void runLeaseConflict() {
        Counter.builder(RUN_LEASE_CONFLICTS)
                .description("Run lease acquisition attempts rejected due to an active lease")
                .register(Metrics.globalRegistry)
                .increment();
    }

    public static void runFenced() {
        Counter.builder(RUN_FENCED)
                .description("Stale run writes or renewals rejected by monotonic fencing token")
                .register(Metrics.globalRegistry)
                .increment();
    }

    public static void modelRetry(int status) {
        Counter.builder(MODEL_RETRIES)
                .description("Model API responses that were retried, tagged by the status the provider returned")
                .tag("status", Integer.toString(status))
                .register(Metrics.globalRegistry)
                .increment();
    }

    public static void runRejected(String reason) {
        Counter.builder(RUN_REJECTED)
                .description("Run admission rejections due to capacity/queue backpressure")
                .tag("reason", reason != null ? reason : "unknown")
                .register(Metrics.globalRegistry)
                .increment();
    }

    /**
     * The clone mirror cache, read from the cache itself: Caffeine counts the hits and misses, and the
     * cache counts the mirrors it drops, because the budget is enforced before a mirror goes in rather
     * than by Caffeine's own eviction.
     */
    public static void bindRepoCache(
            Supplier<CacheStats> stats, LongSupplier evictions, LongSupplier weightBytes, LongSupplier entryCount) {
        FunctionCounter.builder(REPO_CACHE_HITS, stats, s -> s.get().hitCount())
                .description("Clone mirror cache lookups answered from a mirror already held")
                .register(Metrics.globalRegistry);
        FunctionCounter.builder(REPO_CACHE_MISSES, stats, s -> s.get().missCount())
                .description("Clone mirror cache lookups that had to build or refresh a mirror")
                .register(Metrics.globalRegistry);
        FunctionCounter.builder(REPO_CACHE_EVICTIONS, evictions, supplier -> supplier.getAsLong())
                .description("Mirrors dropped to stay inside the disk budget")
                .register(Metrics.globalRegistry);
        Gauge.builder(REPO_CACHE_HIT_RATE, stats, s -> s.get().hitRate())
                .description("Share of clone mirror cache lookups answered from a mirror already held")
                .strongReference(true)
                .register(Metrics.globalRegistry);
        Gauge.builder(REPO_CACHE_WEIGHT, weightBytes, supplier -> (double) supplier.getAsLong())
                .description("Bytes of clone mirror held on disk")
                .strongReference(true)
                .register(Metrics.globalRegistry);
        Gauge.builder(REPO_CACHE_ENTRIES, entryCount, supplier -> (double) supplier.getAsLong())
                .description("Clone mirrors held right now")
                .strongReference(true)
                .register(Metrics.globalRegistry);
    }

    /**
     * The two numbers a reader wants live rather than as a rate. Registered once, at startup, against
     * the service that owns them; the suppliers are held strongly so the gauge cannot go stale because
     * the only reference to it was collected.
     */
    public static void bindRunGauges(IntSupplier activeRuns, IntSupplier queueDepth) {
        Gauge.builder(RUNS_ACTIVE, activeRuns, supplier -> supplier.getAsInt())
                .description("Runs holding a slot right now")
                .strongReference(true)
                .register(Metrics.globalRegistry);
        Gauge.builder(RUN_QUEUE_DEPTH, queueDepth, supplier -> supplier.getAsInt())
                .description("Runs waiting for a slot right now")
                .strongReference(true)
                .register(Metrics.globalRegistry);
    }
}
