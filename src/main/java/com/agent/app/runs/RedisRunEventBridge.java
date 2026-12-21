package com.agent.app.runs;

import com.agent.app.runs.RunRecord.TraceEvent;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.agent.app.metrics.HarnessMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Bridges {@link RunEventBus} across harness instances using Redis Pub/Sub (Lettuce).
 *
 * Only lightweight envelopes (single {@link TraceEvent} or summary metadata + cursor) are sent
 * over Redis, and instances only subscribe to channels for runs with active local watchers.
 */
public final class RedisRunEventBridge implements RunEventBus.Bridge {

    interface PubSubTransport extends AutoCloseable {
        void publish(String channel, String payload);

        void subscribe(String channel);

        void unsubscribe(String channel);

        void onMessage(Consumer<Message> handler);

        @Override
        void close();
    }

    record Message(String channel, String payload) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    static final class Envelope {
        public String type;
        public String origin;
        public String runId;
        public long cursor;
        public RunRecord summary;
        public TraceEvent event;
        public String kind;
        public String text;
    }

    private final RunEventBus eventBus;
    private final PubSubTransport transport;
    private final String channelPrefix;
    private final String instanceId;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Set<String> subscribedChannels = ConcurrentHashMap.newKeySet();

    public RedisRunEventBridge(
            RunEventBus eventBus,
            String redisUri,
            String channelPrefix,
            String instanceId
    ) {
        this(
                eventBus,
                new LettuceTransport(redisUri),
                channelPrefix,
                instanceId
        );
    }

    RedisRunEventBridge(
            RunEventBus eventBus,
            PubSubTransport transport,
            String channelPrefix,
            String instanceId
    ) {
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus must not be null");
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
        this.channelPrefix = (channelPrefix == null || channelPrefix.isBlank())
                ? "agenthandler:run:"
                : channelPrefix.trim();
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId must not be null");
        this.transport.onMessage(this::handleIncoming);
    }

    String channelFor(String runId) {
        return channelPrefix + runId;
    }

    @Override
    public void onWatchStarted(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        String channel = channelFor(runId);
        if (subscribedChannels.add(channel)) {
            transport.subscribe(channel);
        }
    }

    @Override
    public void onWatchStopped(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        String channel = channelFor(runId);
        if (subscribedChannels.remove(channel)) {
            transport.unsubscribe(channel);
        }
    }

    @Override
    public void publishEvent(String runId, long cursor, RunRecord summary, TraceEvent event) {
        Envelope env = new Envelope();
        env.type = "event";
        env.origin = instanceId;
        env.runId = runId;
        env.cursor = cursor;
        env.summary = summary;
        env.event = event;
        send(runId, env);
    }

    @Override
    public void publishState(String runId, long cursor, RunRecord summary) {
        Envelope env = new Envelope();
        env.type = "state";
        env.origin = instanceId;
        env.runId = runId;
        env.cursor = cursor;
        env.summary = summary;
        send(runId, env);
    }

    @Override
    public void publishDelta(String runId, String kind, String text) {
        Envelope env = new Envelope();
        env.type = "delta";
        env.origin = instanceId;
        env.runId = runId;
        env.kind = kind;
        env.text = text;
        send(runId, env);
    }

    @Override
    public void publishClearPartial(String runId) {
        Envelope env = new Envelope();
        env.type = "clear_partial";
        env.origin = instanceId;
        env.runId = runId;
        send(runId, env);
    }

    @Override
    public void publishCancel(String runId) {
        Envelope env = new Envelope();
        env.type = "cancel";
        env.origin = instanceId;
        env.runId = runId;
        send(runId, env);
    }

    private void send(String runId, Envelope env) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        try {
            String json = mapper.writeValueAsString(env);
            transport.publish(channelFor(runId), json);
        } catch (Exception e) {
            System.err.println("Failed to serialize/publish Redis run event for " + runId + ": " + e.getMessage());
        }
    }

    void handleIncoming(Message message) {
        if (message == null || message.payload() == null || message.payload().isBlank()) {
            return;
        }
        try {
            Envelope env = mapper.readValue(message.payload(), Envelope.class);
            if (env.origin != null && env.origin.equals(instanceId)) {
                return;
            }
            if (env.runId == null || env.runId.isBlank() || env.type == null) {
                return;
            }
            switch (env.type) {
                case "event" -> eventBus.deliverRemoteEvent(env.runId, env.cursor, env.summary, env.event);
                case "state" -> eventBus.deliverRemoteState(env.runId, env.cursor, env.summary);
                case "delta" -> eventBus.deliverRemoteDelta(env.runId, env.kind, env.text);
                case "clear_partial" -> eventBus.deliverRemoteClearPartial(env.runId);
                case "cancel" -> eventBus.deliverRemoteCancel(env.runId);
                default -> {
                }
            }
        } catch (Exception e) {
            System.err.println("Failed to process Redis run event: " + e.getMessage());
        }
    }

    @Override
    public void close() {
        subscribedChannels.clear();
        transport.close();
    }

    private static final class LettuceTransport implements PubSubTransport {
        private final RedisClient client;
        private final StatefulRedisConnection<String, String> pubConn;
        private final StatefulRedisPubSubConnection<String, String> subConn;
        private volatile Consumer<Message> handler;

        LettuceTransport(String redisUri) {
            if (redisUri == null || redisUri.isBlank()) {
                throw new IllegalArgumentException("REDIS_URI must not be blank");
            }
            RedisURI uri = RedisURI.create(redisUri.trim());
            uri.setTimeout(Duration.ofSeconds(5));
            this.client = RedisClient.create(uri);
            StatefulRedisConnection<String, String> pub = null;
            StatefulRedisPubSubConnection<String, String> sub = null;
            try {
                pub = client.connect();
                sub = client.connectPubSub();
                sub.addListener(new RedisPubSubAdapter<>() {
                    @Override
                    public void message(String channel, String message) {
                        Consumer<Message> current = handler;
                        if (current != null) {
                            current.accept(new Message(channel, message));
                        }
                    }
                });
            } catch (RuntimeException e) {
                if (sub != null) {
                    try { sub.close(); } catch (Exception ignored) {}
                }
                if (pub != null) {
                    try { pub.close(); } catch (Exception ignored) {}
                }
                try { client.shutdown(); } catch (Exception ignored) {}
                throw e;
            }
            this.pubConn = pub;
            this.subConn = sub;
        }

        @Override
        public void publish(String channel, String payload) {
            // The future is the only place a publish failure shows up: without this, a replica that
            // lost Redis keeps answering locally while every other replica's watchers see nothing.
            pubConn.async().publish(channel, payload).whenComplete((received, failure) -> {
                if (failure != null) {
                    HarnessMetrics.redisPublishFailed();
                    System.err.println("Redis publish failed on " + channel + ": " + failure.getMessage());
                }
            });
        }

        @Override
        public void subscribe(String channel) {
            subConn.async().subscribe(channel);
        }

        @Override
        public void unsubscribe(String channel) {
            subConn.async().unsubscribe(channel);
        }

        @Override
        public void onMessage(Consumer<Message> handler) {
            this.handler = handler;
        }

        @Override
        public void close() {
            try {
                if (subConn.isOpen()) {
                    subConn.close();
                }
            } catch (Exception ignored) {
            }
            try {
                if (pubConn.isOpen()) {
                    pubConn.close();
                }
            } catch (Exception ignored) {
            }
            try {
                client.shutdown();
            } catch (Exception ignored) {
            }
        }
    }
}
