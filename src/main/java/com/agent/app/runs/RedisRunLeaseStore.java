package com.agent.app.runs;

import com.agent.app.metrics.HarnessMetrics;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;

import java.time.Duration;
import java.util.Objects;

/**
 * Redis-backed {@link RunLeaseStore} using atomic Lua scripts for compare-and-set acquisition,
 * compare-and-renew TTL extension, compare-and-delete release, and monotonic fencing tokens.
 */
public final class RedisRunLeaseStore implements RunLeaseStore {

    static final String ACQUIRE_LUA = """
            if redis.call('EXISTS', KEYS[1]) == 1 then
                return -1
            end
            local cur = tonumber(redis.call('GET', KEYS[2]) or '0')
            local floor = tonumber(ARGV[3])
            if cur < floor then
                redis.call('SET', KEYS[2], floor)
            end
            local token = redis.call('INCR', KEYS[2])
            redis.call('PSETEX', KEYS[1], ARGV[2], ARGV[1] .. ':' .. token)
            return token
            """;

    static final String RENEW_LUA = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """;

    static final String RELEASE_LUA = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """;

    interface LuaTransport extends AutoCloseable {
        long evalAcquire(String leaseKey, String fenceKey, String instanceId, long ttlMs, long minEpochFloor);

        long evalRenew(String leaseKey, String ownerToken, long ttlMs);

        long evalRelease(String leaseKey, String ownerToken);

        @Override
        void close();
    }

    private final LuaTransport transport;
    private final String keyPrefix;

    public RedisRunLeaseStore(String redisUri) {
        this(redisUri, "agenthandler:");
    }

    public RedisRunLeaseStore(String redisUri, String keyPrefix) {
        this(new LettuceLuaTransport(redisUri), keyPrefix);
    }

    RedisRunLeaseStore(LuaTransport transport, String keyPrefix) {
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
        this.keyPrefix = (keyPrefix == null || keyPrefix.isBlank()) ? "agenthandler:" : keyPrefix.trim();
    }

    String leaseKey(String runId) {
        return keyPrefix + "lease:" + runId;
    }

    String fenceKey(String runId) {
        return keyPrefix + "fence:" + runId;
    }

    @Override
    public long acquire(String runId, String instanceId, Duration ttl, long minEpochFloor) {
        long ttlMs = Math.max(1L, ttl.toMillis());
        long token = transport.evalAcquire(
                leaseKey(runId),
                fenceKey(runId),
                instanceId,
                ttlMs,
                Math.max(0L, minEpochFloor)
        );
        if (token < 0L) {
            HarnessMetrics.runLeaseConflict();
            throw new LeaseConflictException("Run is already locked: " + runId);
        }
        return token;
    }

    @Override
    public boolean renew(String runId, String instanceId, long token, Duration ttl) {
        long ttlMs = Math.max(1L, ttl.toMillis());
        long renewed = transport.evalRenew(leaseKey(runId), ownerValue(instanceId, token), ttlMs);
        if (renewed <= 0L) {
            HarnessMetrics.runFenced();
            return false;
        }
        return true;
    }

    @Override
    public void release(String runId, String instanceId, long token) {
        transport.evalRelease(leaseKey(runId), ownerValue(instanceId, token));
    }

    @Override
    public void close() {
        transport.close();
    }

    static String ownerValue(String instanceId, long token) {
        return instanceId + ":" + token;
    }

    private static final class LettuceLuaTransport implements LuaTransport {
        private final RedisClient client;
        private final StatefulRedisConnection<String, String> conn;

        LettuceLuaTransport(String redisUri) {
            if (redisUri == null || redisUri.isBlank()) {
                throw new IllegalArgumentException("REDIS_URI must not be blank");
            }
            RedisURI uri = RedisURI.create(redisUri.trim());
            uri.setTimeout(Duration.ofSeconds(5));
            this.client = RedisClient.create(uri);
            StatefulRedisConnection<String, String> opened = null;
            try {
                opened = client.connect();
            } catch (RuntimeException e) {
                try { client.shutdown(); } catch (Exception ignored) {}
                throw e;
            }
            this.conn = opened;
        }

        @Override
        public long evalAcquire(String leaseKey, String fenceKey, String instanceId, long ttlMs, long minEpochFloor) {
            Long res = conn.sync().eval(
                    ACQUIRE_LUA,
                    ScriptOutputType.INTEGER,
                    new String[]{leaseKey, fenceKey},
                    instanceId,
                    Long.toString(ttlMs),
                    Long.toString(minEpochFloor)
            );
            return res != null ? res : -1L;
        }

        @Override
        public long evalRenew(String leaseKey, String ownerToken, long ttlMs) {
            Long res = conn.sync().eval(
                    RENEW_LUA,
                    ScriptOutputType.INTEGER,
                    new String[]{leaseKey},
                    ownerToken,
                    Long.toString(ttlMs)
            );
            return res != null ? res : 0L;
        }

        @Override
        public long evalRelease(String leaseKey, String ownerToken) {
            Long res = conn.sync().eval(
                    RELEASE_LUA,
                    ScriptOutputType.INTEGER,
                    new String[]{leaseKey},
                    ownerToken
            );
            return res != null ? res : 0L;
        }

        @Override
        public void close() {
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
