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

    public static String getSandboxImage() {
        return getOrDefault("SANDBOX_IMAGE", "theharness-sandbox:latest");
    }

    /**
     * {@code none} by default: a shell driven by a model does not get a network unless someone says so.
     * Set {@code SANDBOX_NETWORK=bridge} when a run has to install packages.
     */
    public static String getSandboxNetwork() {
        return getOrDefault("SANDBOX_NETWORK", "none");
    }

    public static String getSandboxMemory() {
        return getOrDefault("SANDBOX_MEMORY", "1g");
    }

    public static String getSandboxCpus() {
        return getOrDefault("SANDBOX_CPUS", "1.0");
    }

    public static int getSandboxPidsLimit() {
        String value = get("SANDBOX_PIDS_LIMIT");
        if (value == null || value.isBlank()) {
            return 256;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("SANDBOX_PIDS_LIMIT must be a whole number, got: " + value);
        }
    }

    public static Path getSandboxWorkspaceDir() {
        String value = get("SANDBOX_WORKSPACE_DIR");
        return Path.of(value == null || value.isBlank() ? "workspaces" : value.trim());
    }

    public static String get(String key) {
        String value = System.getenv(key);
        return (value != null && !value.isBlank()) ? value : DOT_ENV.get(key);
    }

    private static String getOrDefault(String key, String fallback) {
        String value = get(key);
        return (value != null && !value.isBlank()) ? value.trim() : fallback;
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
