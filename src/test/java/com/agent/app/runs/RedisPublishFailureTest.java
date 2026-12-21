package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.metrics.HarnessMetrics;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;

/**
 * A publish to the Redis bridge fails in a future nobody reads unless it is read deliberately, and
 * the symptom is invisible from this instance: its own watchers still get their updates, and only
 * another replica's stream goes quiet. It is counted so the failure can be seen at all.
 */
class RedisPublishFailureTest {

    @Test
    void aFailedPublishIsCounted() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
        try {
            HarnessMetrics.redisPublishFailed();
            HarnessMetrics.redisPublishFailed();

            double counted = registry.get(HarnessMetrics.REDIS_PUBLISH_FAILURES).counter().count();
            assertTrue(counted >= 2.0, "the failure is counted, not swallowed: " + counted);
        } finally {
            Metrics.removeRegistry(registry);
        }
    }
}
