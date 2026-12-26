package com.agent.app.tools;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RepoCacheTest {

    private static final String URL = "https://github.com/owner/name";

    @TempDir
    Path tempDir;

    private static final class MutableClock extends Clock {
        private final AtomicLong millis = new AtomicLong(1_000_000L);

        void advance(Duration delta) {
            millis.addAndGet(delta.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }

    /** A git that records what it was asked to do, and can fail on demand. */
    private static final class FakeGit implements HostFetchTools.CommandRunner {
        final List<List<String>> commands = new ArrayList<>();
        boolean mirrorCloneWorks = true;
        boolean fetchWorks = true;
        /** Bytes of packfile each mirror gets, so a test can fill a weight budget on purpose. */
        long bytesPerMirror = 0;

        @Override
        public ExecutionResult run(List<String> command, Duration timeout) {
            commands.add(command);
            if (command.contains("--mirror")) {
                if (!mirrorCloneWorks) {
                    return new ExecutionResult(128, "fatal: repository not found", false);
                }
                Path mirror = Path.of(command.get(command.size() - 1));
                try {
                    Files.createDirectories(mirror.resolve("refs"));
                    if (bytesPerMirror > 0) {
                        Files.write(mirror.resolve("objects.pack"), new byte[(int) bytesPerMirror]);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return new ExecutionResult(0, "", false);
            }
            if (command.contains("fetch")) {
                return fetchWorks
                        ? new ExecutionResult(0, "", false)
                        : new ExecutionResult(1, "fatal: could not read from remote", false);
            }
            return new ExecutionResult(0, "", false);
        }

        long mirrorClones() {
            return commands.stream().filter(command -> command.contains("--mirror")).count();
        }

        long fetches() {
            return commands.stream().filter(command -> command.contains("fetch")).count();
        }
    }

    @Test
    void theFirstCloneMakesAMirrorAndTheSecondIsServedFromIt() throws Exception {
        FakeGit git = new FakeGit();
        MutableClock clock = new MutableClock();
        RepoCache cache = new RepoCache(tempDir.resolve("cache"), Duration.ofMinutes(5), clock, git);

        Path first = cache.ensure(URL);
        Path second = cache.ensure(URL);

        assertEquals(first, second);
        assertTrue(Files.isDirectory(first));
        assertEquals(1, git.mirrorClones(), "the repository is fetched into a mirror once");
        assertEquals(0, git.fetches(), "a fresh mirror is not refreshed again");
        assertEquals(List.of("git", "-c", "credential.helper=", "clone", "--mirror", "--quiet", "--", URL, first.toString()),
                git.commands.get(0));
    }

    @Test
    void aSecondLookupIsAHitAndDoesNotCloneAgain() throws Exception {
        FakeGit git = new FakeGit();
        RepoCache cache = new RepoCache(tempDir.resolve("cache"), Duration.ofMinutes(5), new MutableClock(), git);

        Path first = cache.ensure(URL);
        Path second = cache.ensure(URL);

        assertEquals(first, second, "a hit hands back the same mirror");
        assertEquals(1, git.mirrorClones(), "the repository is cloned into a mirror once");
        assertEquals(0, git.fetches(), "a hit does not even ask the remote");
        assertEquals(1, cache.stats().missCount(), "the first lookup was a miss");
        assertEquals(1, cache.stats().hitCount(), "the second lookup was a hit");
        assertEquals(0.5, cache.stats().hitRate(), 1e-9);
        assertEquals(1, cache.entryCount());
    }

    @Test
    void theWeightBudgetDropsTheColdestMirrorAndTakesItsFilesWithIt() throws Exception {
        FakeGit git = new FakeGit();
        git.bytesPerMirror = 600;
        RepoCache cache = new RepoCache(tempDir.resolve("cache"), Duration.ofMinutes(5), new MutableClock(), git, 1_000);

        Path first = cache.ensure("https://github.com/owner/first");
        Path second = cache.ensure("https://github.com/owner/second");

        assertTrue(Files.isDirectory(second), "the mirror this clone asked for is served");
        assertFalse(Files.exists(first), "the mirror that had to go is deleted from the disk");
        assertEquals(1, cache.evictionCount(), "one mirror was dropped to stay inside the budget");
        assertEquals(1, cache.entryCount());
        assertTrue(cache.weightBytes() <= 1_000, "held bytes " + cache.weightBytes() + " stay inside the budget");

        assertEquals(second, cache.ensure("https://github.com/owner/second"));
        assertEquals(2, git.mirrorClones(), "a mirror still in the cache is not cloned again");

        Path rebuilt = cache.ensure("https://github.com/owner/first");
        assertEquals(3, git.mirrorClones(), "a dropped mirror is built again from the remote");
        assertTrue(Files.isDirectory(rebuilt));
        assertFalse(Files.exists(second), "and the one it replaces goes the same way");
    }

    @Test
    void aRefreshDoesNotCountTheSameMirrorTwice() throws Exception {
        FakeGit git = new FakeGit();
        git.bytesPerMirror = 600;
        MutableClock clock = new MutableClock();
        RepoCache cache = new RepoCache(tempDir.resolve("cache"), Duration.ofMinutes(5), clock, git, 1_000);

        Path mirror = cache.ensure(URL);
        clock.advance(Duration.ofMinutes(6));
        assertEquals(mirror, cache.ensure(URL));

        assertEquals(1, git.fetches(), "the refresh did ask the remote");
        assertEquals(1, cache.entryCount(), "the mirror replaced its own entry rather than adding one");
        assertEquals(RepoCache.sizeOnDisk(mirror), cache.weightBytes(), "its bytes are counted once");
        assertEquals(0, cache.evictionCount(), "and nothing had to be dropped to make room for it");
    }

    @Test
    void aMirrorBiggerThanTheWholeBudgetIsServedButNotCached() throws Exception {
        FakeGit git = new FakeGit();
        git.bytesPerMirror = 5_000;
        RepoCache cache = new RepoCache(tempDir.resolve("cache"), Duration.ofMinutes(5), new MutableClock(), git, 1_000);

        Path mirror = cache.ensure(URL);

        assertTrue(Files.isDirectory(mirror), "the clone that asked for it still gets its mirror");
        assertEquals(0, cache.entryCount(), "it is not kept, because keeping it would evict it on the spot");
        assertEquals(0, cache.evictionCount());
        assertEquals(0, cache.weightBytes());
    }

    @Test
    void aMirrorOlderThanTheTtlIsRefreshedAndAFreshOneIsNot() throws Exception {
        FakeGit git = new FakeGit();
        MutableClock clock = new MutableClock();
        RepoCache cache = new RepoCache(tempDir.resolve("cache"), Duration.ofMinutes(5), clock, git);

        Path mirror = cache.ensure(URL);
        clock.advance(Duration.ofMinutes(4));
        cache.ensure(URL);
        assertEquals(0, git.fetches(), "four minutes old is still fresh at a five minute ttl");

        clock.advance(Duration.ofMinutes(2));
        cache.ensure(URL);
        assertEquals(1, git.fetches(), "six minutes old is refreshed");
        assertEquals(List.of("git", "-C", mirror.toString(), "-c", "credential.helper=", "fetch", "--quiet", "--prune", "--no-tags"),
                git.commands.get(git.commands.size() - 1));

        clock.advance(Duration.ofMinutes(1));
        cache.ensure(URL);
        assertEquals(1, git.fetches(), "the refresh reset the clock");
    }

    @Test
    void aFailedRefreshThrowsSoTheCallerCanCloneDirectly() throws Exception {
        FakeGit git = new FakeGit();
        MutableClock clock = new MutableClock();
        RepoCache cache = new RepoCache(tempDir.resolve("cache"), Duration.ZERO, clock, git);

        cache.ensure(URL);
        git.fetchWorks = false;

        IOException error = assertThrows(IOException.class, () -> cache.ensure(URL));
        assertTrue(error.getMessage().contains("could not read from remote"), error.getMessage());
    }

    @Test
    void aFailedFirstCloneLeavesNoHalfMadeMirrorBehind() {
        FakeGit git = new FakeGit();
        git.mirrorCloneWorks = false;
        RepoCache cache = new RepoCache(tempDir.resolve("cache"), Duration.ofMinutes(5), new MutableClock(), git);

        assertThrows(IOException.class, () -> cache.ensure(URL));
        assertFalse(Files.exists(tempDir.resolve("cache").resolve(RepoCache.keyFor(URL) + ".git")));
    }

    @Test
    void keysAreStableReadableAndDistinct() {
        String key = RepoCache.keyFor(URL);
        assertEquals(key, RepoCache.keyFor(URL));
        assertEquals(key, RepoCache.keyFor(URL + "/"));
        assertTrue(key.startsWith("name-"), key);
        assertNotEquals(key, RepoCache.keyFor("https://github.com/other/name"));
        assertTrue(RepoCache.keyFor("https://github.com/owner/a-really-long-repository-name-that-keeps-going-on").length() < 60);
    }

    @Test
    void aCloneFromTheMirrorHasTheRepositorysFilesAndTheRealOrigin() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        Path source = tempDir.resolve("source");
        Files.createDirectories(source);
        git(source, "init", "--quiet", "-b", "main");
        Files.writeString(source.resolve("readme.md"), "first\n");
        git(source, "add", ".");
        git(source, "commit", "--quiet", "-m", "first");

        HostFetchTools.CommandRunner runner = (command, timeout) ->
                DockerSandboxExecutor.runProcess(command, timeout, chunk -> {}, () -> {}, () -> false);
        MutableClock clock = new MutableClock();
        RepoCache cache = new RepoCache(tempDir.resolve("cache"), Duration.ofMinutes(5), clock, runner);

        Path mirror = cache.ensure(source.toUri().toString());
        Path clone = tempDir.resolve("clone");
        assertEquals(0, runner.run(List.of("git", "clone", "--quiet", "file://" + mirror, clone.toString()),
                Duration.ofSeconds(60)).exitCode());
        assertEquals("first\n", Files.readString(clone.resolve("readme.md")));

        // A commit made after the mirror was fetched only shows up once the mirror is refreshed.
        Files.writeString(source.resolve("readme.md"), "second\n");
        git(source, "add", ".");
        git(source, "commit", "--quiet", "-m", "second");
        clock.advance(Duration.ofMinutes(6));
        Path refreshed = cache.ensure(source.toUri().toString());
        Path second = tempDir.resolve("clone2");
        assertEquals(0, runner.run(List.of("git", "clone", "--quiet", "file://" + refreshed, second.toString()),
                Duration.ofSeconds(60)).exitCode());
        assertEquals("second\n", Files.readString(second.resolve("readme.md")));
    }

    private static boolean gitAvailable() {
        try {
            return new ProcessBuilder("git", "--version").redirectErrorStream(true).start().waitFor() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(dir.toString());
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("GIT_AUTHOR_NAME", "bench");
        builder.environment().put("GIT_AUTHOR_EMAIL", "bench@example.test");
        builder.environment().put("GIT_COMMITTER_NAME", "bench");
        builder.environment().put("GIT_COMMITTER_EMAIL", "bench@example.test");
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes());
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed: " + output);
        }
    }
}
