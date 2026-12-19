package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.config.Config;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunRecord.TraceEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class RedisRunEventBridgeTest {

    private static final class InMemoryBroker {
        final List<String> subscribed = new ArrayList<>();
        final List<String> unsubscribed = new ArrayList<>();
        final List<RedisRunEventBridge.Message> published = new ArrayList<>();
        final List<Consumer<RedisRunEventBridge.Message>> consumers = new CopyOnWriteArrayList<>();

        RedisRunEventBridge.PubSubTransport newTransport() {
            return new RedisRunEventBridge.PubSubTransport() {
                private Consumer<RedisRunEventBridge.Message> handler;

                @Override
                public void publish(String channel, String payload) {
                    RedisRunEventBridge.Message msg = new RedisRunEventBridge.Message(channel, payload);
                    published.add(msg);
                    for (Consumer<RedisRunEventBridge.Message> c : consumers) {
                        c.accept(msg);
                    }
                }

                @Override
                public void subscribe(String channel) {
                    subscribed.add(channel);
                }

                @Override
                public void unsubscribe(String channel) {
                    unsubscribed.add(channel);
                }

                @Override
                public void onMessage(Consumer<RedisRunEventBridge.Message> handler) {
                    this.handler = handler;
                    consumers.add(handler);
                }

                @Override
                public void close() {
                    if (handler != null) {
                        consumers.remove(handler);
                    }
                }
            };
        }
    }

    @Test
    void bridgesEventsAndDeltasAcrossInstancesWithoutSelfEcho() throws Exception {
        InMemoryBroker broker = new InMemoryBroker();
        RunEventBus busA = new RunEventBus();
        RunEventBus busB = new RunEventBus();
        try (RedisRunEventBridge bridgeA = new RedisRunEventBridge(busA, broker.newTransport(), "harness:run:", "inst-a");
             RedisRunEventBridge bridgeB = new RedisRunEventBridge(busB, broker.newTransport(), "harness:run:", "inst-b")) {
            busA.setBridge(bridgeA);
            busB.setBridge(bridgeB);

            List<RunEventBus.RunUpdate> updatesOnA = new ArrayList<>();
            List<RunEventBus.RunUpdate> updatesOnB = new ArrayList<>();
            List<String> deltasOnB = new ArrayList<>();

            AutoCloseable subA = busA.subscribeUpdates("run-1", updatesOnA::add);
            AutoCloseable subB1 = busB.subscribeUpdates("run-1", updatesOnB::add);
            AutoCloseable subB2 = busB.subscribeDeltas("run-1", (k, t) -> deltasOnB.add(k + ":" + t));

            // Ref-counted: watching twice on B only subscribes once on Redis
            assertEquals(List.of("harness:run:run-1", "harness:run:run-1"), broker.subscribed);

            RunRecord summary = new RunRecord("run-1", "hi");
            summary.status = RunStatus.RUNNING;
            summary.step = 1;
            TraceEvent ev = new TraceEvent(1000L, "ev-tool-c1", "tool", 2, "run_command", "{}",
                    null, 12L, null, null, null, ToolCallStatus.COMPLETED, null);

            busA.publishDelta("run-1", "text", "hel");
            busA.publishEvent(7L, summary, ev);
            summary.status = RunStatus.COMPLETED;
            busA.publishState(8L, summary);

            // Instance A sees its own local updates once each (self-echo ignored)
            assertEquals(2, updatesOnA.size());
            // Instance B receives both updates + streamed delta over Redis bridge
            assertEquals(2, updatesOnB.size());
            assertEquals(7L, updatesOnB.get(0).cursor());
            assertEquals("ev-tool-c1", updatesOnB.get(0).event().id());
            assertEquals(8L, updatesOnB.get(1).cursor());
            assertEquals(RunStatus.COMPLETED, updatesOnB.get(1).summary().status);
            assertEquals(List.of("text:hel"), deltasOnB);

            subA.close();
            subB1.close();
            // Still watched by delta subscriber on B, so no unsubscribe yet
            assertEquals(1, broker.unsubscribed.size()); // A unsubscribed
            subB2.close();
            assertEquals(2, broker.unsubscribed.size());
            assertTrue(broker.unsubscribed.contains("harness:run:run-1"));
        }
    }

    @Test
    void liveRedisCrossInstancePubSubRoundTrip() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getProperty("test.redis")),
                "Set -Dtest.redis=true to run against live Redis");
        String redisUri = Config.getRedisUri();
        Assumptions.assumeTrue(redisUri != null && !redisUri.isBlank(), "REDIS_URI not set");

        String prefix = "agenthandler:it:" + UUID.randomUUID().toString().substring(0, 8) + ":";
        String runId = "run-" + UUID.randomUUID();
        RunEventBus busA = new RunEventBus();
        RunEventBus busB = new RunEventBus();

        try (RedisRunEventBridge bridgeA = new RedisRunEventBridge(busA, redisUri, prefix, "inst-a");
             RedisRunEventBridge bridgeB = new RedisRunEventBridge(busB, redisUri, prefix, "inst-b")) {
            busA.setBridge(bridgeA);
            busB.setBridge(bridgeB);

            CountDownLatch gotDelta = new CountDownLatch(1);
            CountDownLatch gotUpdate = new CountDownLatch(1);
            List<RunEventBus.RunUpdate> updates = new CopyOnWriteArrayList<>();
            List<String> deltas = new CopyOnWriteArrayList<>();

            try (AutoCloseable subU = busB.subscribeUpdates(runId, u -> {
                     updates.add(u);
                     if (u.cursor() == 11L) {
                         gotUpdate.countDown();
                     }
                 });
                 AutoCloseable subD = busB.subscribeDeltas(runId, (k, t) -> {
                     deltas.add(k + ":" + t);
                     gotDelta.countDown();
                 })) {
                // Allow Lettuce async SUBSCRIBE to complete before publishing
                Thread.sleep(300);

                RunRecord summary = new RunRecord(runId, "live redis test");
                summary.status = RunStatus.RUNNING;
                TraceEvent ev = new TraceEvent(1000L, "ev-step-1", "step", 0, "step 1",
                        null, null, null, null, null, null, null, null);
                busA.publishDelta(runId, "text", "hello");
                busA.publishEvent(11L, summary, ev);

                assertTrue(gotDelta.await(5, TimeUnit.SECONDS), "expected streamed delta on remote instance");
                assertTrue(gotUpdate.await(5, TimeUnit.SECONDS), "expected cursor update on remote instance");
                assertEquals(List.of("text:hello"), deltas);
                assertEquals(11L, updates.get(0).cursor());
                assertEquals("ev-step-1", updates.get(0).event().id());
            }
        }
    }
}
