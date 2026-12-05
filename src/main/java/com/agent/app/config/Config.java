package com.agent.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public class Config {

    private static final Map<String, String> DOT_ENV = loadDotEnv(Path.of(".env"));

    public static String getOpenAiApiKey() {
        String key = get("OPENAI_API_KEY");
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("OPENAI_API_KEY is not set");
        }
        return key;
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
