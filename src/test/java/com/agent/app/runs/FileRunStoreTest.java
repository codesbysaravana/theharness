package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunRecord.TraceEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileRunStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void aSecondSaveKeepsTheEventsItCarries(@TempDir Path dir) throws Exception {
        FileRunStore store = new FileRunStore(dir);
        RunRecord record = new RunRecord("run-two-saves", "check log");

        TraceEvent first = new TraceEvent("ev-step-1", "step", 0, "step 1",
                null, null, null, null, null, null, null, null);
        TraceEvent second = new TraceEvent("ev-step-2", "step", 0, "step 2",
                null, null, null, null, null, null, null, null);
        record.events = new java.util.ArrayList<>(List.of(first, second));
        store.save(record);

        TraceEvent third = new TraceEvent("ev-step-3", "step", 0, "step 3",
                null, null, null, null, null, null, null, null);
        record.events.add(third);
        store.save(record);

        RunRecord reloaded = store.load("run-two-saves").orElseThrow();
        assertEquals(List.of("ev-step-1", "ev-step-2", "ev-step-3"),
                reloaded.events.stream().map(TraceEvent::id).toList(),
                "a save that carries new events must not drop them");
    }

    @Test
    void appendsEventsToJsonlAndKeepsSnapshotCompact(@TempDir Path dir) throws Exception {
        FileRunStore store = new FileRunStore(dir);
        RunRecord record = new RunRecord("run-append", "check log");
        record.totalTokens = 420;
        store.save(record);

        TraceEvent step1 = new TraceEvent("ev-step-1", "step", 0, "step 1",
                null, null, null, null, null, null, null, null);
        TraceEvent toolRunning = new TraceEvent("ev-tool-1", "tool", 2, "run_command",
                "{}", null, null, null, null, null, ToolCallStatus.RUNNING, null);
        TraceEvent stdout = new TraceEvent("ev-stdout-1", "stdout", 3, "stdout",
                "hello\n", null, null, null, null, null, null, null);
        TraceEvent toolDone = new TraceEvent("ev-tool-1", "tool", 2, "run_command",
                "{}", null, 25L, null, null, null, ToolCallStatus.COMPLETED, null);

        store.appendEvent("run-append", step1);
        store.appendEvent("run-append", toolRunning);
        store.appendEvent("run-append", stdout);
        store.appendEvent("run-append", toolDone);

        record.status = RunStatus.COMPLETED;
        record.events = List.of(step1, toolDone, stdout);
        store.save(record);

        Path jsonPath = dir.resolve("run-append.json");
        Path jsonlPath = dir.resolve("run-append.events.jsonl");
        assertTrue(Files.exists(jsonlPath));
        assertEquals(4, Files.readAllLines(jsonlPath).size());

        String stateJson = Files.readString(jsonPath);
        assertFalse(stateJson.contains("ev-stdout-1"), "state snapshot must not rewrite event payloads");

        RunRecord reloaded = store.load("run-append").orElseThrow();
        assertEquals(420, reloaded.totalTokens);
        assertEquals(3, reloaded.events.size());
        assertEquals("ev-step-1", reloaded.events.get(0).id());
        assertEquals("ev-tool-1", reloaded.events.get(1).id());
        assertEquals(ToolCallStatus.COMPLETED, reloaded.events.get(1).status());
        assertEquals("ev-stdout-1", reloaded.events.get(2).id());
    }

    @Test
    void keepsTheRunTimingFieldsThroughTheSnapshot(@TempDir Path dir) throws Exception {
        FileRunStore store = new FileRunStore(dir);
        RunRecord record = new RunRecord("run-timing", "how long did it take");
        record.admittedAt = 1_000L;
        record.firstModelCallAt = 1_050L;
        record.firstToolCallAt = 1_400L;
        record.sandboxReadyAt = 1_900L;
        store.save(record);

        RunRecord reloaded = store.load("run-timing").orElseThrow();
        assertEquals(1_000L, reloaded.admittedAt);
        assertEquals(1_050L, reloaded.firstModelCallAt);
        assertEquals(1_400L, reloaded.firstToolCallAt);
        assertEquals(1_900L, reloaded.sandboxReadyAt);

        List<RunRecord> listed = store.listAll();
        assertEquals(1_900L, listed.get(0).sandboxReadyAt, "the list reads the same snapshot");
    }

    @Test
    void keepsTheTimestampOfEveryEventThroughTheAppendOnlyLog(@TempDir Path dir) throws Exception {
        FileRunStore store = new FileRunStore(dir);
        store.save(new RunRecord("run-ts", "when did it happen"));

        TraceEvent step = new TraceEvent(1_700_000_000_123L, "ev-step-1", "step", 0, "step 1",
                null, null, null, null, null, null, null, null);
        TraceEvent stdout = new TraceEvent(1_700_000_002_456L, "ev-stdout-1", "stdout", 3, "stdout",
                "hello\n", null, null, null, null, null, null, null);
        store.appendEvent("run-ts", step);
        store.appendEvent("run-ts", stdout);

        RunRecord reloaded = store.load("run-ts").orElseThrow();
        assertEquals(2, reloaded.events.size());
        assertEquals(1_700_000_000_123L, reloaded.events.get(0).ts());
        assertEquals(1_700_000_002_456L, reloaded.events.get(1).ts());
    }

    @Test
    void migratesInlineEventsOnInitialSaveAndListsWithoutEvents() {
        FileRunStore store = new FileRunStore(tempDir);
        RunRecord record = new RunRecord("run-legacy-save", "hi");
        record.totalTokens = 77;
        record.events = List.of(new TraceEvent(
                "ev-1", "step", 0, "step 1", null, null, null, null, null, null, null, null
        ));
        store.save(record);

        RunRecord loaded = store.load("run-legacy-save").orElseThrow();
        assertEquals(1, loaded.events.size());
        assertEquals("ev-1", loaded.events.get(0).id());

        List<RunRecord> listed = store.listAll();
        assertEquals(1, listed.size());
        assertEquals(77, listed.get(0).totalTokens);
        assertTrue(listed.get(0).events.isEmpty(), "listAll reads metadata only");
    }
}
