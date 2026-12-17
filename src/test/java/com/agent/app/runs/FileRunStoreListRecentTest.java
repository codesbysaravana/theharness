package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A run list asks for a page. These tests are about what that page costs on a directory that has
 * grown, not about the JSON: the old shape parsed every record and applied the limit afterwards, so
 * twenty of five thousand cost five thousand reads.
 *
 * <p>The cost is counted, not timed. An earlier version of this test compared how long the page
 * took against how long reading everything took and called a page that was not three times faster a
 * page that read the whole directory; on a CI runner the two measurements came out 182 ms against
 * 491 ms and the test failed on a page that was doing exactly the right thing. A count of the
 * records parsed says the same thing about the code and nothing about the machine.
 */
class FileRunStoreListRecentTest {

    private static final int RUNS = 5_000;
    /** About the size of a run record that has a real prompt and a real answer in it. */
    private static final int PROMPT_CHARS = 4_000;

    @Test
    void aPageOfTheNewestRunsParsesOnlyTheRecordsItReturns(@TempDir Path dir) throws Exception {
        seedRuns(dir, RUNS, "user-1");
        FileRunStore store = new FileRunStore(dir);

        store.resetParsedRecordCount();
        List<RunRecord> all = store.listAll();
        long allParses = store.parsedRecordCount();

        store.resetParsedRecordCount();
        List<RunRecord> page = store.listRecent("user-1", 20);
        long pageParses = store.parsedRecordCount();

        assertEquals(RUNS, all.size(), "the reading-everything list is the one being compared against");
        assertEquals(RUNS, allParses, "the full list parses every record on disk");
        assertEquals(20, page.size());
        assertEquals("run-" + RUNS, page.get(0).runId, "newest modified first");
        assertEquals("run-" + (RUNS - 19), page.get(19).runId);
        assertEquals(20, pageParses,
                "a page of 20 of " + RUNS + " runs parsed " + pageParses + " records:"
                        + " the page is reading the whole directory");
    }

    @Test
    void aPageSkipsRunsThatBelongToSomebodyElseAndKeepsLooking(@TempDir Path dir) throws Exception {
        seedAlternatingRuns(dir, 40);
        FileRunStore store = new FileRunStore(dir);

        store.resetParsedRecordCount();
        List<RunRecord> mine = store.listRecent("user-1", 5);

        assertEquals(List.of("run-39", "run-37", "run-35", "run-33", "run-31"),
                mine.stream().map(record -> record.runId).toList());
        assertTrue(mine.stream().allMatch(record -> "user-1".equals(record.userId)));
        assertEquals(10, store.parsedRecordCount(),
                "five of somebody else's runs are read past and no more: ten files for five results");
    }

    @Test
    void aPageWithoutALimitIsEveryRunNewestFirst(@TempDir Path dir) throws Exception {
        seedRuns(dir, 4, "user-1");
        FileRunStore store = new FileRunStore(dir);

        List<RunRecord> all = store.listRecent(null, null);

        assertEquals(List.of("run-4", "run-3", "run-2", "run-1"),
                all.stream().map(record -> record.runId).toList());
    }

    /** Run files written straight to the directory, so seeding five thousand is not five thousand saves. */
    private static void seedRuns(Path dir, int count, String userId) throws Exception {
        String template = runJsonTemplate(dir, userId);
        for (int i = 1; i <= count; i++) {
            writeRun(dir, template, i, userId, i);
        }
    }

    private static void seedAlternatingRuns(Path dir, int count) throws Exception {
        String template = runJsonTemplate(dir, "user-1");
        for (int i = 1; i <= count; i++) {
            writeRun(dir, template, i, i % 2 == 0 ? "user-2" : "user-1", i);
        }
    }

    private static String runJsonTemplate(Path dir, String userId) throws Exception {
        FileRunStore store = new FileRunStore(dir);
        RunRecord template = new RunRecord("run-0", "list me");
        template.prompt = "list me ".repeat(PROMPT_CHARS / 8);
        template.userId = userId;
        template.status = RunStatus.COMPLETED;
        store.save(template);
        String json = Files.readString(dir.resolve("run-0.json"));
        Files.delete(dir.resolve("run-0.json"));
        Files.deleteIfExists(dir.resolve("run-0.events.jsonl"));
        return json;
    }

    private static void writeRun(Path dir, String template, int index, String userId, int modifiedOrder)
            throws Exception {
        String body = template
                .replace("\"runId\":\"run-0\"", "\"runId\":\"run-" + index + "\"")
                .replace("\"userId\":\"user-1\"", "\"userId\":\"" + userId + "\"");
        Path file = dir.resolve("run-" + index + ".json");
        Files.writeString(file, body);
        Files.setLastModifiedTime(file, FileTime.fromMillis(1_600_000_000_000L + modifiedOrder * 1_000L));
    }

    /**
     * The page is also what keeps one bad record from taking the list down: an old file that cannot be
     * read is only a problem for a caller that asked for it.
     */
    @Test
    void aPageOfTheNewestRunsDoesNotMindAnOldRecordItCannotRead(@TempDir Path dir) throws Exception {
        String template = runJsonTemplate(dir, "user-1");
        for (int i = 1; i <= RUNS - 20; i++) {
            Path file = dir.resolve("run-" + i + ".json");
            Files.writeString(file, "{ this file was cut off");
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_600_000_000_000L + i * 1_000L));
        }
        for (int i = RUNS - 19; i <= RUNS; i++) {
            writeRun(dir, template, i, "user-1", i);
        }
        FileRunStore store = new FileRunStore(dir);

        store.resetParsedRecordCount();
        List<RunRecord> page = store.listRecent("user-1", 20);

        assertEquals(20, page.size());
        assertEquals("run-" + RUNS, page.get(0).runId);
        assertEquals(20, store.parsedRecordCount(),
                "the twenty newest are all that is read: an older file that cannot be parsed is not a page's problem");
    }
}
