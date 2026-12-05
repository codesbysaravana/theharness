package com.agent.app.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsEnvFile() throws IOException {
        Path envFile = tempDir.resolve(".env");
        Files.writeString(envFile, "# comment\nOPENAI_API_KEY=sk-test-123\n");

        Map<String, String> parsed = Config.loadDotEnv(envFile);

        assertEquals("sk-test-123", parsed.get("OPENAI_API_KEY"));
    }

    @Test
    void missingEnvFileReturnsEmpty() {
        assertTrue(Config.loadDotEnv(tempDir.resolve("missing.env")).isEmpty());
    }
}
