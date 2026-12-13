package com.agent.app.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public class Config {

    private static final Map<String, String> DOT_ENV = loadDotEnv(Path.of(".env"));
    private static final String DEFAULT_AUTH_SERVICE_URL = "http://localhost:8081";

    public static String getOpenAiApiKey() {
        String key = get("OPENAI_API_KEY");
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("OPENAI_API_KEY is not set");
        }
        return key;
    }

    public static String getJwtSecret() {
        String secret = get("JWT_SECRET");
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("JWT_SECRET is not set");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("JWT_SECRET must be at least 32 bytes");
        }
        return secret;
    }

    public static String getAuthServiceUrl() {
        String url = get("AUTH_SERVICE_URL");
        return (url != null && !url.isBlank()) ? url.replaceAll("/+$", "") : DEFAULT_AUTH_SERVICE_URL;
    }

    public static String get(String key) {
        String value = System.getenv(key);
        return (value != null && !value.isBlank()) ? value : DOT_ENV.get(key);
    }

    static Map<String, String> loadDotEnv(Path path) {
        Map<String, String> env = new HashMap<>();
        if (!Files.exists(path)) {
            return env;
        }
        try {
            for (String line : Files.readAllLines(path)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq > 0) {
                    env.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to read .env", e);
        }
        return env;
    }
}
