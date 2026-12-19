package com.agent.app.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        Files.writeString(envFile, "# comment\nOPENAI_API_KEY=sk-test-123\nDATABASE_URI=\"postgresql://u:p@host:6543/db\"\n");

        Map<String, String> parsed = Config.loadDotEnv(envFile);

        assertEquals("sk-test-123", parsed.get("OPENAI_API_KEY"));
        assertEquals("postgresql://u:p@host:6543/db", parsed.get("DATABASE_URI"));
    }

    @Test
    void missingEnvFileReturnsEmpty() {
        assertTrue(Config.loadDotEnv(tempDir.resolve("missing.env")).isEmpty());
    }

    @Test
    void parseNonNegativeIntAllowsZeroAndRefusesNegatives() {
        assertEquals(4, Config.parseNonNegativeInt("MAX_RUNS_PER_USER", null, 4));
        assertEquals(0, Config.parseNonNegativeInt("MAX_RUNS_PER_USER", "0", 4));
        assertEquals(12, Config.parseNonNegativeInt("MAX_RUNS_PER_USER", " 12 ", 4));
        assertThrows(IllegalStateException.class, () -> Config.parseNonNegativeInt("MAX_RUNS_PER_USER", "-1", 4));
        assertThrows(IllegalStateException.class, () -> Config.parseNonNegativeInt("MAX_RUNS_PER_USER", "lots", 4));
    }

    @Test
    void parsePositiveIntValidatesValues() {
        assertEquals(4, Config.parsePositiveInt("MAX_CONCURRENT_RUNS", null, 4));
        assertEquals(4, Config.parsePositiveInt("MAX_CONCURRENT_RUNS", "  ", 4));
        assertEquals(8, Config.parsePositiveInt("MAX_CONCURRENT_RUNS", " 8 ", 4));
        assertThrows(IllegalStateException.class, () -> Config.parsePositiveInt("MAX_CONCURRENT_RUNS", "0", 4));
        assertThrows(IllegalStateException.class, () -> Config.parsePositiveInt("MAX_CONCURRENT_RUNS", "-2", 4));
        assertThrows(IllegalStateException.class, () -> Config.parsePositiveInt("MAX_CONCURRENT_RUNS", "nope", 4));
    }

    @Test
    void parsePositiveLongValidatesValues() {
        assertEquals(60_000L, Config.parsePositiveLong("RUN_STALE_TIMEOUT_MS", null, 60_000L));
        assertEquals(15_000L, Config.parsePositiveLong("RUN_STALE_TIMEOUT_MS", " 15000 ", 60_000L));
        assertThrows(IllegalStateException.class, () -> Config.parsePositiveLong("RUN_STALE_TIMEOUT_MS", "0", 60_000L));
        assertThrows(IllegalStateException.class, () -> Config.parsePositiveLong("RUN_STALE_TIMEOUT_MS", "abc", 60_000L));
    }

    @Test
    void modelProviderDefaultsToOpenAiAndAcceptsTheStub() {
        assertEquals(Config.MODEL_PROVIDER_OPENAI, Config.parseModelProvider(null));
        assertEquals(Config.MODEL_PROVIDER_OPENAI, Config.parseModelProvider("   "));
        assertEquals(Config.MODEL_PROVIDER_OPENAI, Config.parseModelProvider("OpenAI"));
        assertEquals(Config.MODEL_PROVIDER_STUB, Config.parseModelProvider(" STUB "));
        assertThrows(IllegalStateException.class, () -> Config.parseModelProvider("anthropic"));
    }

    @Test
    void theStubRefusesToRunBesideARealKeyUnlessToldTwice() {
        assertThrows(
                IllegalStateException.class,
                () -> Config.checkStubIsDeliberate(Config.MODEL_PROVIDER_STUB, "sk-real", false)
        );
        Config.checkStubIsDeliberate(Config.MODEL_PROVIDER_STUB, "sk-real", true);
        Config.checkStubIsDeliberate(Config.MODEL_PROVIDER_STUB, null, false);
        Config.checkStubIsDeliberate(Config.MODEL_PROVIDER_STUB, "  ", false);
        Config.checkStubIsDeliberate(Config.MODEL_PROVIDER_OPENAI, "sk-real", false);
    }

    @Test
    void stubFlagParsingIsStrict() {
        assertTrue(Config.isTrue("true"));
        assertTrue(Config.isTrue(" TRUE "));
        assertTrue(Config.isTrue("1"));
        assertEquals(false, Config.isTrue("yes"));
        assertEquals(false, Config.isTrue(null));
    }

    @Test
    void redisEventChannelPrefixDefaultsAndTrims() {
        assertEquals("agenthandler:run:", Config.parseChannelPrefix(null));
        assertEquals("agenthandler:run:", Config.parseChannelPrefix("   "));
        assertEquals("custom:run:", Config.parseChannelPrefix(" custom:run: "));
    }

    @Test
    void leaseStoreModeSelectsRedisWhenConfiguredInAutoMode() {
        assertEquals("postgres", Config.parseLeaseStoreMode(null, null));
        assertEquals("postgres", Config.parseLeaseStoreMode("auto", "  "));
        assertEquals("redis", Config.parseLeaseStoreMode("auto", "rediss://localhost:6379"));
        assertEquals("postgres", Config.parseLeaseStoreMode("postgres", "rediss://localhost:6379"));
        assertEquals("redis", Config.parseLeaseStoreMode(" REDIS ", null));
        assertThrows(IllegalStateException.class, () -> Config.parseLeaseStoreMode("etcd", null));
    }

    @Test
    void theDatabasePoolFollowsTheRunCapInsteadOfAFixedNumber() {
        // The old pinned value was 10 while 32 runs could be active, so the pool was the queue.
        assertEquals(36, Config.resolveDatabasePoolSize(null, 32));
        assertEquals(14, Config.resolveDatabasePoolSize(" ", 10));
        // Never narrower than the floor, never wider than the cap a pooler will take.
        assertEquals(10, Config.resolveDatabasePoolSize(null, 1));
        assertEquals(64, Config.resolveDatabasePoolSize(null, 512));
        // An explicit setting wins, and is clamped so a typo cannot ask for thousands.
        assertEquals(24, Config.resolveDatabasePoolSize("24", 32));
        assertEquals(200, Config.resolveDatabasePoolSize("5000", 32));
        assertThrows(IllegalStateException.class, () -> Config.resolveDatabasePoolSize("0", 32));
    }

    @Test
    void admissionStoreModeSelectsRedisWhenConfiguredInAutoMode() {
        assertEquals("local", Config.parseAdmissionStoreMode(null, null));
        assertEquals("local", Config.parseAdmissionStoreMode("auto", " "));
        assertEquals("redis", Config.parseAdmissionStoreMode("auto", "rediss://localhost:6379"));
        assertEquals("local", Config.parseAdmissionStoreMode("local", "rediss://localhost:6379"));
        assertEquals("redis", Config.parseAdmissionStoreMode(" REDIS ", null));
        assertThrows(IllegalStateException.class, () -> Config.parseAdmissionStoreMode("kafka", null));
    }

    @Test
    void conversationStoreModeFollowsRunStoreInAutoMode() {
        assertEquals("file", Config.parseConversationStoreMode(null, "file"));
        assertEquals("postgres", Config.parseConversationStoreMode("auto", "postgres"));
        assertEquals("file", Config.parseConversationStoreMode("file", "postgres"));
        assertEquals("postgres", Config.parseConversationStoreMode(" POSTGRES ", "file"));
        assertThrows(IllegalStateException.class, () -> Config.parseConversationStoreMode("sqlite", "file"));
    }
}
