package com.auth.infrastructure.redis;

import java.time.Duration;

import com.auth.config.Config;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI; //thread safe
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands; //multiplexing

public class RedisConnection {
    private static final RedisClient client;
    private static final StatefulRedisConnection<String, String> connection;

    static {
        Config appConfig = Config.loadConfig();
        String uriStr = appConfig.redisConfig().redisUri();
        if (uriStr == null || uriStr.isBlank()) {
            uriStr = "redis://localhost:6379";
        }

        RedisURI redisURI = RedisURI.create(uriStr);
        redisURI.setTimeout(Duration.ofSeconds(5));

        client = RedisClient.create(redisURI);
        connection = client.connect();
    }

    private RedisConnection() {}

    public static RedisAsyncCommands<String, String> getAsyncCommands() {
        return connection.async();
    }

    public static StatefulRedisConnection<String, String> getConnection() {
        return connection;
    }

    public static void close() {
        if (connection != null && connection.isOpen()) {
            connection.close();
        }
        if (client != null) {
            client.shutdown();
        }
    }
}

// Multiplexing: ability to send many requests or actions in a single connection (TCP)

// Keys are Strings: e.g., "auth:sess:32bd1e9e-00fb...", "auth:user:priyan:sessions".
// Values are Strings: e.g., "userId", "1792857426", "priyan@example.com".