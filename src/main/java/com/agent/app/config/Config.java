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

    /**
     * Hosts {@code fetch_url} and {@code git_clone} may read from, comma separated, with
     * {@code *.example.com} matching subdomains. Unset means the built-in public GitHub set; anything set
     * replaces that list entirely, so a deployment names exactly what a run may read.
     */
    public static java.util.List<String> getFetchAllowedHosts() {
        java.util.List<String> configured =
                com.agent.app.tools.HostFetchTools.parseHosts(get("FETCH_ALLOWED_HOSTS"));
        return configured.isEmpty()
                ? com.agent.app.tools.HostFetchTools.DEFAULT_HOSTS
                : java.util.List.copyOf(configured);
    }

    public static String getSandboxMemory() {
        return getOrDefault("SANDBOX_MEMORY", "1g");
    }

    public static String getSandboxCpus() {
        return getOrDefault("SANDBOX_CPUS", "1.0");
    }

    public static int getSandboxPidsLimit() {
        return getPositiveInt("SANDBOX_PIDS_LIMIT", 256);
    }

    public static int getMaxConcurrentRuns() {
        return getPositiveInt("MAX_CONCURRENT_RUNS", 4);
    }

    public static int getMaxToolSteps() {
        return getPositiveInt("MAX_TOOL_STEPS", 12);
    }

    public static java.time.Duration getSandboxIdleTtl() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("SANDBOX_IDLE_TTL_SECONDS", get("SANDBOX_IDLE_TTL_SECONDS"), 45L)
        );
    }

    public static java.time.Duration getSandboxCommandTimeout() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("SANDBOX_COMMAND_TIMEOUT_SECONDS", get("SANDBOX_COMMAND_TIMEOUT_SECONDS"), 60L)
        );
    }

    public static java.time.Duration getRunWallClock() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("RUN_WALL_CLOCK_SECONDS", get("RUN_WALL_CLOCK_SECONDS"), 300L)
        );
    }

    public static java.time.Duration getWorkspaceRetention() {
        return java.time.Duration.ofDays(
                parsePositiveLong("WORKSPACE_RETENTION_DAYS", get("WORKSPACE_RETENTION_DAYS"), 7L)
        );
    }

    public static long getStaleRunTimeoutMs() {
        return parsePositiveLong("RUN_STALE_TIMEOUT_MS", get("RUN_STALE_TIMEOUT_MS"), 60_000L);
    }

    static long parsePositiveLong(String key, String value, long fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        long parsed;
        try {
            parsed = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + " must be a whole number, got: " + value);
        }
        if (parsed < 1L) {
            throw new IllegalStateException(key + " must be at least 1, got: " + parsed);
        }
        return parsed;
    }

    /**
     * How much earlier conversation a new turn may carry before the older turns are cut down to a
     * digest. Roughly four characters to a token.
     */
    public static int getConversationHistoryTokenBudget() {
        return getPositiveInt(
                "CONVERSATION_HISTORY_TOKEN_BUDGET",
                com.agent.app.conversations.ConversationCompactor.DEFAULT_TOKEN_BUDGET
        );
    }

    public static Path getConversationStoreDir() {
        String value = get("CONVERSATIONS_DIR");
        return Path.of(value == null || value.isBlank() ? "conversations" : value.trim());
    }

    public static Path getSandboxWorkspaceDir() {
        String value = get("SANDBOX_WORKSPACE_DIR");
        return Path.of(value == null || value.isBlank() ? "workspaces" : value.trim());
    }

    public static String get(String key) {
        String value = System.getenv(key);
        return (value != null && !value.isBlank()) ? value : DOT_ENV.get(key);
    }

    static int parsePositiveInt(String key, String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + " must be a whole number, got: " + value);
        }
        if (parsed < 1) {
            throw new IllegalStateException(key + " must be at least 1, got: " + parsed);
        }
        return parsed;
    }

    private static int getPositiveInt(String key, int fallback) {
        return parsePositiveInt(key, get(key), fallback);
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
