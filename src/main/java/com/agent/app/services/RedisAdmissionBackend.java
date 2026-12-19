package com.agent.app.services;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Redis-backed {@link AdmissionBackend} enforcing a cluster-wide concurrency cap and bounded FIFO
 * queue across all harness instances using atomic Lua scripts and pub/sub wakeups.
 */
public final class RedisAdmissionBackend implements AdmissionBackend {

    static final String TRY_ACQUIRE_OR_ENQUEUE_LUA = """
            local now = tonumber(ARGV[2])
            local slotExp = tonumber(ARGV[3])
            local maxConcurrent = tonumber(ARGV[4])
            local maxQueued = tonumber(ARGV[5])
            local maxPerUser = tonumber(ARGV[6])
            local userId = ARGV[7]
            local queueDeadline = tonumber(ARGV[8])
            local allowQueue = tonumber(ARGV[9])

            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            for _ = 1, 64 do
                local head = redis.call('LINDEX', KEYS[2], 0)
                if not head then break end
                local meta = redis.call('HGET', KEYS[3], head)
                if not meta then
                    redis.call('LPOP', KEYS[2])
                else
                    local sep = string.find(meta, '|', 1, true)
                    local dl = tonumber(sep and string.sub(meta, 1, sep - 1) or meta) or 0
                    if dl < now then
                        redis.call('LPOP', KEYS[2])
                        redis.call('HDEL', KEYS[3], head)
                    else
                        break
                    end
                end
            end

            if userId ~= '' and maxPerUser > 0 then
                redis.call('ZREMRANGEBYSCORE', KEYS[4], '-inf', now)
                if not redis.call('ZSCORE', KEYS[4], ARGV[1]) and redis.call('ZCARD', KEYS[4]) >= maxPerUser then
                    return 2
                end
            end

            if redis.call('ZCARD', KEYS[1]) < maxConcurrent and redis.call('LLEN', KEYS[2]) == 0 then
                redis.call('ZADD', KEYS[1], slotExp, ARGV[1])
                if userId ~= '' then
                    redis.call('ZADD', KEYS[4], slotExp, ARGV[1])
                end
                return 1
            end

            if allowQueue == 0 then
                return 4
            end

            if maxQueued <= 0 or redis.call('LLEN', KEYS[2]) >= maxQueued then
                return 3
            end

            redis.call('RPUSH', KEYS[2], ARGV[1])
            redis.call('HSET', KEYS[3], ARGV[1], tostring(queueDeadline) .. '|' .. userId)
            if userId ~= '' then
                redis.call('ZADD', KEYS[4], queueDeadline, ARGV[1])
            end
            return 0
            """;

    static final String TRY_PROMOTE_LUA = """
            local now = tonumber(ARGV[2])
            local slotExp = tonumber(ARGV[3])
            local maxConcurrent = tonumber(ARGV[4])
            local userId = ARGV[5]

            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            for _ = 1, 64 do
                local head = redis.call('LINDEX', KEYS[2], 0)
                if not head then break end
                local meta = redis.call('HGET', KEYS[3], head)
                if not meta then
                    redis.call('LPOP', KEYS[2])
                else
                    local sep = string.find(meta, '|', 1, true)
                    local dl = tonumber(sep and string.sub(meta, 1, sep - 1) or meta) or 0
                    if dl < now then
                        redis.call('LPOP', KEYS[2])
                        redis.call('HDEL', KEYS[3], head)
                    else
                        break
                    end
                end
            end

            local head = redis.call('LINDEX', KEYS[2], 0)
            if head == ARGV[1] and redis.call('ZCARD', KEYS[1]) < maxConcurrent then
                redis.call('LPOP', KEYS[2])
                redis.call('HDEL', KEYS[3], ARGV[1])
                redis.call('ZADD', KEYS[1], slotExp, ARGV[1])
                if userId ~= '' then
                    redis.call('ZADD', KEYS[4], slotExp, ARGV[1])
                end
                return 1
            end

            local myMeta = redis.call('HGET', KEYS[3], ARGV[1])
            if not myMeta then
                return -1
            end
            local sep = string.find(myMeta, '|', 1, true)
            local myDl = tonumber(sep and string.sub(myMeta, 1, sep - 1) or myMeta) or 0
            if myDl < now then
                redis.call('LREM', KEYS[2], 0, ARGV[1])
                redis.call('HDEL', KEYS[3], ARGV[1])
                return -1
            end
            return 0
            """;

    static final String RELEASE_LUA = """
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('LREM', KEYS[2], 0, ARGV[1])
            redis.call('HDEL', KEYS[3], ARGV[1])
            if ARGV[2] ~= '' then
                redis.call('ZREM', KEYS[4], ARGV[1])
            end
            return 1
            """;

    static final String RENEW_SLOT_LUA = """
            if redis.call('ZSCORE', KEYS[1], ARGV[1]) then
                redis.call('ZADD', KEYS[1], tonumber(ARGV[3]), ARGV[1])
                if ARGV[4] ~= '' then
                    redis.call('ZADD', KEYS[4], tonumber(ARGV[3]), ARGV[1])
                end
                return 1
            end
            return 0
            """;

    interface Transport extends AutoCloseable {
        long evalAcquire(String[] keys, String[] args);

        long evalPromote(String[] keys, String[] args);

        void evalRelease(String[] keys, String[] args);

        long evalRenew(String[] keys, String[] args);

        void publishFreed(String channel);

        void onFreed(String channel, Runnable listener);

        long countActive(String activeKey, long nowMs);

        long countQueue(String queueKey);

        long countUser(String userKey, long nowMs);

        @Override
        void close();
    }

    private final Transport transport;
    private final String prefix;
    private final Clock clock;
    private final List<Runnable> slotFreedListeners = new CopyOnWriteArrayList<>();

    public RedisAdmissionBackend(String redisUri) {
        this(redisUri, "agenthandler:admission:", Clock.systemUTC());
    }

    public RedisAdmissionBackend(String redisUri, String prefix, Clock clock) {
        this(new LettuceTransport(redisUri), prefix, clock);
    }

    RedisAdmissionBackend(Transport transport, String prefix, Clock clock) {
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
        this.prefix = (prefix == null || prefix.isBlank()) ? "agenthandler:admission:" : prefix.trim();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.transport.onFreed(slotFreedChannel(), this::notifyListeners);
    }

    private String activeKey() {
        return prefix + "active";
    }

    private String queueKey() {
        return prefix + "queue";
    }

    private String qmetaKey() {
        return prefix + "qmeta";
    }

    private String userKey(String userId) {
        String safe = (userId == null || userId.isBlank()) ? "__anonymous__" : userId.trim();
        return prefix + "user:" + safe;
    }

    private String slotFreedChannel() {
        return prefix + "slot_freed";
    }

    @Override
    public EnqueueState tryAcquireOrEnqueue(
            String runId,
            String userId,
            int maxConcurrentRuns,
            int maxQueuedRuns,
            int maxRunsPerUser,
            Duration slotTtl,
            long queueDeadlineMs,
            boolean allowQueue
    ) {
        long now = clock.millis();
        long slotExp = now + Math.max(1L, slotTtl.toMillis());
        String uid = userId == null ? "" : userId.trim();
        long code = transport.evalAcquire(
                new String[]{activeKey(), queueKey(), qmetaKey(), userKey(uid)},
                new String[]{
                        runId,
                        Long.toString(now),
                        Long.toString(slotExp),
                        Integer.toString(maxConcurrentRuns),
                        Integer.toString(maxQueuedRuns),
                        Integer.toString(maxRunsPerUser),
                        uid,
                        Long.toString(queueDeadlineMs),
                        allowQueue ? "1" : "0"
                }
        );
        return switch ((int) code) {
            case 1 -> EnqueueState.ADMITTED;
            case 0 -> EnqueueState.QUEUED;
            case 2 -> EnqueueState.REJECTED_USER_CAP;
            case 3 -> EnqueueState.REJECTED_QUEUE_FULL;
            default -> EnqueueState.REJECTED_SLOTS_FULL;
        };
    }

    @Override
    public WaitState tryPromote(String runId, String userId, int maxConcurrentRuns, Duration slotTtl) {
        long now = clock.millis();
        long slotExp = now + Math.max(1L, slotTtl.toMillis());
        String uid = userId == null ? "" : userId.trim();
        long code = transport.evalPromote(
                new String[]{activeKey(), queueKey(), qmetaKey(), userKey(uid)},
                new String[]{
                        runId,
                        Long.toString(now),
                        Long.toString(slotExp),
                        Integer.toString(maxConcurrentRuns),
                        uid
                }
        );
        if (code == 1L) {
            return WaitState.PROMOTED;
        }
        if (code == 0L) {
            return WaitState.WAITING;
        }
        return WaitState.TIMED_OUT;
    }

    @Override
    public AutoCloseable onSlotFreed(Runnable listener) {
        if (listener == null) {
            return () -> {};
        }
        slotFreedListeners.add(listener);
        return () -> slotFreedListeners.remove(listener);
    }

    @Override
    public void release(String runId, String userId) {
        String uid = userId == null ? "" : userId.trim();
        try {
            transport.evalRelease(
                    new String[]{activeKey(), queueKey(), qmetaKey(), userKey(uid)},
                    new String[]{runId, uid}
            );
            transport.publishFreed(slotFreedChannel());
        } catch (RuntimeException e) {
            System.err.println("Failed to release admission slot in Redis for run " + runId + ": " + e.getMessage());
        }
    }

    @Override
    public boolean renew(String runId, String userId, Duration slotTtl) {
        if (runId == null || runId.isBlank()) {
            return false;
        }
        String uid = userId == null ? "" : userId.trim();
        long now = clock.millis();
        long slotExp = now + Math.max(1L, slotTtl.toMillis());
        try {
            return transport.evalRenew(
                    new String[]{activeKey(), queueKey(), qmetaKey(), userKey(uid)},
                    new String[]{runId, Long.toString(now), Long.toString(slotExp), uid}
            ) == 1L;
        } catch (RuntimeException e) {
            // A renewal that cannot reach Redis leaves the deadline where it is. The run keeps going;
            // the slot may be taken by someone else if the outage outlasts it, which is the same
            // outcome as the process dying, and it is not worth failing a live run over.
            System.err.println("Failed to renew admission slot in Redis for run " + runId + ": " + e.getMessage());
            return true;
        }
    }

    @Override
    public int activeRuns() {
        return (int) Math.max(0L, transport.countActive(activeKey(), clock.millis()));
    }

    @Override
    public int queueDepth() {
        return (int) Math.max(0L, transport.countQueue(queueKey()));
    }

    @Override
    public int activeRunsFor(String userId) {
        if (userId == null || userId.isBlank()) {
            return 0;
        }
        return (int) Math.max(0L, transport.countUser(userKey(userId), clock.millis()));
    }

    @Override
    public void close() {
        slotFreedListeners.clear();
        transport.close();
    }

    private void notifyListeners() {
        for (Runnable listener : slotFreedListeners) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static final class LettuceTransport implements Transport {
        private final RedisClient client;
        private final StatefulRedisConnection<String, String> conn;
        private final StatefulRedisPubSubConnection<String, String> subConn;
        private volatile Runnable freedListener;

        LettuceTransport(String redisUri) {
            if (redisUri == null || redisUri.isBlank()) {
                throw new IllegalArgumentException("REDIS_URI must not be blank");
            }
            RedisURI uri = RedisURI.create(redisUri.trim());
            uri.setTimeout(Duration.ofSeconds(5));
            this.client = RedisClient.create(uri);
            StatefulRedisConnection<String, String> c = null;
            StatefulRedisPubSubConnection<String, String> s = null;
            try {
                c = client.connect();
                s = client.connectPubSub();
                s.addListener(new RedisPubSubAdapter<>() {
                    @Override
                    public void message(String channel, String message) {
                        Runnable listener = freedListener;
                        if (listener != null) {
                            listener.run();
                        }
                    }
                });
            } catch (RuntimeException e) {
                if (s != null) {
                    try { s.close(); } catch (Exception ignored) {}
                }
                if (c != null) {
                    try { c.close(); } catch (Exception ignored) {}
                }
                try { client.shutdown(); } catch (Exception ignored) {}
                throw e;
            }
            this.conn = c;
            this.subConn = s;
        }

        @Override
        public long evalAcquire(String[] keys, String[] args) {
            Long res = conn.sync().eval(TRY_ACQUIRE_OR_ENQUEUE_LUA, ScriptOutputType.INTEGER, keys, args);
            return res != null ? res : 4L;
        }

        @Override
        public long evalPromote(String[] keys, String[] args) {
            Long res = conn.sync().eval(TRY_PROMOTE_LUA, ScriptOutputType.INTEGER, keys, args);
            return res != null ? res : -1L;
        }

        @Override
        public void evalRelease(String[] keys, String[] args) {
            conn.sync().eval(RELEASE_LUA, ScriptOutputType.INTEGER, keys, args);
        }

        @Override
        public long evalRenew(String[] keys, String[] args) {
            Long res = conn.sync().eval(RENEW_SLOT_LUA, ScriptOutputType.INTEGER, keys, args);
            return res != null ? res : 0L;
        }

        @Override
        public void publishFreed(String channel) {
            conn.async().publish(channel, "1");
        }

        @Override
        public void onFreed(String channel, Runnable listener) {
            this.freedListener = listener;
            subConn.async().subscribe(channel);
        }

        @Override
        public long countActive(String activeKey, long nowMs) {
            conn.sync().zremrangebyscore(activeKey, io.lettuce.core.Range.create(Double.NEGATIVE_INFINITY, (double) nowMs));
            Long count = conn.sync().zcard(activeKey);
            return count != null ? count : 0L;
        }

        @Override
        public long countQueue(String queueKey) {
            Long count = conn.sync().llen(queueKey);
            return count != null ? count : 0L;
        }

        @Override
        public long countUser(String userKey, long nowMs) {
            conn.sync().zremrangebyscore(userKey, io.lettuce.core.Range.create(Double.NEGATIVE_INFINITY, (double) nowMs));
            Long count = conn.sync().zcard(userKey);
            return count != null ? count : 0L;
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
                if (conn.isOpen()) {
                    conn.close();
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
