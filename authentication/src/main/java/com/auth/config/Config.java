package com.auth.config;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

public class Config {

    public record DatabaseConfig(String dbUri) {}
    public record RedisConfig(String redisUri) {}
    public record JwtConfig(String secret, long expirationMs) {}

    private final DatabaseConfig databaseConfig;
    private final RedisConfig redisConfig;
    private final JwtConfig jwtConfig;

    private static volatile Config INSTANCE;

    public Config(DatabaseConfig databaseConfig, RedisConfig redisConfig, JwtConfig jwtConfig) {
        this.databaseConfig = databaseConfig;
        this.redisConfig = redisConfig;
        this.jwtConfig = jwtConfig;
    }

    public DatabaseConfig databaseConfig() {
        return databaseConfig;
    }

    public RedisConfig redisConfig() {
        return redisConfig;
    }

    public JwtConfig jwtConfig() {
        return jwtConfig;
    }

    public static Config loadConfig() {
        if (INSTANCE == null) {
            synchronized (Config.class) {
                if (INSTANCE == null) {
                    INSTANCE = initConfig();
                }
            }
        }
        return INSTANCE;
    }

    public static void reset() {
        synchronized (Config.class) {
            INSTANCE = null;
        }
    }

    private static Config initConfig() {
        Map<String, String> dotEnv = readDotEnv();

        // 1. DATABASE_URI
        String dbUri = getEnv(dotEnv, "DATABASE_URI");

        // 2. REDIS_URI
        String redisUri = getEnv(dotEnv, "REDIS_URI");
        if (redisUri == null || redisUri.isBlank()) {
            redisUri = "redis://localhost:6379";
        }

        // 3. JWT_SECRET - NO FALLBACK: Fail startup immediately if missing or insecure
        String jwtSecret = getEnv(dotEnv, "JWT_SECRET");
        if (jwtSecret == null || jwtSecret.isBlank()) {
            throw new IllegalStateException(
                "\n========================================================================\n" +
                "FATAL CONFIGURATION ERROR: 'JWT_SECRET' is missing!\n" +
                "The JWT secret must be provided via JWT_SECRET environment variable or .env.\n" +
                "Hardcoded default fallback keys have been removed to prevent token forgery.\n" +
                "Generate a cryptographically secure 256/512-bit key using:\n" +
                "  openssl rand -base64 64\n" +
                "========================================================================\n"
            );
        }

        byte[] secretBytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < 32) {
            throw new IllegalStateException(
                "\n========================================================================\n" +
                "FATAL CONFIGURATION ERROR: 'JWT_SECRET' is too short (" + secretBytes.length + " bytes)!\n" +
                "The JWT secret must be at least 32 bytes (256 bits) for HMAC-SHA signing.\n" +
                "========================================================================\n"
            );
        }

        // 4. JWT_EXPIRATION_MS (defaults to 24 hours if unspecified)
        String expirationStr = getEnv(dotEnv, "JWT_EXPIRATION_MS");
        long expirationMs = 24 * 60 * 60 * 1000L;
        if (expirationStr != null && !expirationStr.isBlank()) {
            try {
                expirationMs = Long.parseLong(expirationStr.trim());
            } catch (NumberFormatException ignored) {}
        }

        return new Config(
                new DatabaseConfig(dbUri),
                new RedisConfig(redisUri),
                new JwtConfig(jwtSecret, expirationMs)
        );
    }

    private static String getEnv(Map<String, String> dotEnv, String key) {
        String sysEnv = System.getenv(key);
        if (sysEnv != null && !sysEnv.isBlank()) {
            return sysEnv.trim();
        }
        return dotEnv.get(key);
    }

    private static Map<String, String> readDotEnv() {
        Map<String, String> envMap = new HashMap<>();
        File envFile = new File(".env");
        if (!envFile.exists() || !envFile.isFile()) {
            return envMap;
        }

        try (BufferedReader reader = new BufferedReader(new FileReader(envFile))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int eqIdx = line.indexOf('=');
                if (eqIdx > 0) {
                    String key = line.substring(0, eqIdx).trim();
                    String val = line.substring(eqIdx + 1).trim();
                    if ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'"))) {
                        if (val.length() >= 2) {
                            val = val.substring(1, val.length() - 1);
                        }
                    }
                    envMap.put(key, val);
                }
            }
        } catch (Exception ignored) {}
        return envMap;
    }
}
