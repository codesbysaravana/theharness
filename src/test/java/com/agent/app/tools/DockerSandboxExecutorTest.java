package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.agent.app.workspace.WorkspaceManager;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DockerSandboxExecutorTest {

    @TempDir
    Path tempDir;

    private SandboxSpec spec() {
        return new SandboxSpec("theharness-sandbox:latest", "none", "1g", "1.0", 256, tempDir);
    }

    @Test
    void cachesWarmContainerWithoutReinspectingAndEvictsAfterIdleTtl() throws Exception {
        List<List<String>> commands = new ArrayList<>();
        AtomicInteger createdCount = new AtomicInteger(0);
        MutableClock clock = new MutableClock(1_000L);
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        Path ws = workspaces.ensureWorkspace("run-42");

        DockerSandboxExecutor executor = new DockerSandboxExecutor(
                spec(),
                (cmd, timeout) -> {
                    commands.add(cmd);
                    if ("inspect".equals(cmd.get(1))) {
                        return new ExecutionResult(1, "Error: No such object", false);
                    }
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-" + createdCount.incrementAndGet() + "\n", false);
                    }
                    return new ExecutionResult(0, "ok", false);
                },
                Duration.ofSeconds(30),
                clock,
                false
        );

        ExecutionResult first = executor.execute("run-42", ws, "ls", Duration.ofSeconds(10));
        assertEquals(0, first.exitCode());
        assertEquals(3, commands.size()); // inspect by name, docker run, docker exec
        assertEquals(1, executor.cachedContainerCount());

        // Second command reuses warm container with zero inspect/run calls
        clock.advanceMillis(10_000L);
        ExecutionResult second = executor.execute("run-42", ws, "pwd", Duration.ofSeconds(10));
        assertEquals(0, second.exitCode());
        assertEquals(4, commands.size());
        assertEquals(List.of("docker", "exec", "cid-1", "sh", "-c", "pwd"), commands.get(3));

        // Still under TTL -> nothing evicted
        clock.advanceMillis(20_000L);
        assertEquals(0, executor.evictIdle());
        assertEquals(1, executor.cachedContainerCount());

        // Past 30s TTL -> evicted via docker rm -f, workspace stays intact
        clock.advanceMillis(15_000L);
        assertEquals(1, executor.evictIdle());
        assertEquals(0, executor.cachedContainerCount());
        assertEquals(List.of("docker", "rm", "-f", "cid-1"), commands.get(4));

        // Subsequent command transparently creates a fresh container on the same workspace
        ExecutionResult third = executor.execute("run-42", ws, "cat out.txt", Duration.ofSeconds(10));
        assertEquals(0, third.exitCode());
        assertEquals(2, createdCount.get());
        assertEquals(List.of("docker", "exec", "cid-2", "sh", "-c", "cat out.txt"), commands.get(7));
    }

    @Test
    void doesNotEvictWhileCommandIsInFlight() throws Exception {
        MutableClock clock = new MutableClock(1_000L);
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        Path ws = workspaces.ensureWorkspace("run-busy");
        CountDownLatch inExec = new CountDownLatch(1);
        CountDownLatch allowExecFinish = new CountDownLatch(1);

        DockerSandboxExecutor executor = new DockerSandboxExecutor(
                spec(),
                (cmd, timeout) -> {
                    if ("inspect".equals(cmd.get(1))) {
                        return new ExecutionResult(1, "", false);
                    }
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-busy", false);
                    }
                    if ("exec".equals(cmd.get(1))) {
                        inExec.countDown();
                        assertTrue(allowExecFinish.await(5, TimeUnit.SECONDS));
                    }
                    return new ExecutionResult(0, "done", false);
                },
                Duration.ofSeconds(10),
                clock,
                false
        );

        Thread runner = Thread.ofVirtual().start(() -> {
            try {
                executor.execute("run-busy", ws, "sleep 5", Duration.ofSeconds(10));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        assertTrue(inExec.await(5, TimeUnit.SECONDS));
        clock.advanceMillis(60_000L);
        assertEquals(0, executor.evictIdle(), "in-flight container must never be evicted mid-command");

        allowExecFinish.countDown();
        runner.join(5_000L);
        assertEquals(1, executor.cachedContainerCount());
    }

    @Test
    void wakesStoppedOrRecreatsMissingCachedContainer() throws Exception {
        List<List<String>> commands = new ArrayList<>();
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        Path ws = workspaces.ensureWorkspace("run-wake");
        final int[] execCalls = {0};

        DockerSandboxExecutor executor = new DockerSandboxExecutor(
                spec(),
                (cmd, timeout) -> {
                    commands.add(cmd);
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-1", false);
                    }
                    if ("exec".equals(cmd.get(1))) {
                        execCalls[0]++;
                        if (execCalls[0] == 2) {
                            return new ExecutionResult(1, "Error response from daemon: container cid-1 is not running", false);
                        }
                        return new ExecutionResult(0, "ok", false);
                    }
                    if ("inspect".equals(cmd.get(1))) {
                        return execCalls[0] == 0
                                ? new ExecutionResult(1, "No such object", false)
                                : new ExecutionResult(0, "false\n", false);
                    }
                    if ("start".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-1\n", false);
                    }
                    return new ExecutionResult(0, "", false);
                },
                Duration.ofSeconds(30),
                Clock.systemUTC(),
                false
        );

        executor.execute("run-wake", ws, "first", Duration.ofSeconds(10));
        commands.clear();

        ExecutionResult second = executor.execute("run-wake", ws, "second", Duration.ofSeconds(10));
        assertEquals(0, second.exitCode());
        assertEquals(List.of("docker", "exec", "cid-1", "sh", "-c", "second"), commands.get(0));
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "cid-1"), commands.get(1));
        assertEquals(List.of("docker", "start", "cid-1"), commands.get(2));
        assertEquals(List.of("docker", "exec", "cid-1", "sh", "-c", "second"), commands.get(3));
    }

    @Test
    void sweepsOrphansUsingContainerNamesWithoutTemplateQuotes() {
        List<List<String>> commands = new ArrayList<>();
        DockerSandboxExecutor executor = new DockerSandboxExecutor(
                spec(),
                (cmd, timeout) -> {
                    commands.add(cmd);
                    if ("ps".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "aaa111 theharness-run-live\nbbb222 theharness-run-dead\n", false);
                    }
                    return new ExecutionResult(0, "removed", false);
                },
                Duration.ofSeconds(30),
                Clock.systemUTC(),
                false
        );

        int removed = executor.sweepOrphans(Set.of("run-live"));
        assertEquals(1, removed);
        assertEquals(List.of(
                "docker", "ps", "-a",
                "--filter", "label=app=theharness",
                "--format", "{{.ID}} {{.Names}}"
        ), commands.get(0));
        assertEquals(List.of("docker", "rm", "-f", "bbb222"), commands.get(1));
    }

    @Test
    void runProcessDrainsOutputOnCallingThreadAndTimesOutCleanly() throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");

        ExecutionResult ok = DockerSandboxExecutor.runProcess(
                List.of(javaBin, "-cp", classpath, ProcessHelper.class.getName(), "fast"),
                Duration.ofSeconds(10)
        );
        assertFalse(ok.timedOut());
        assertEquals(0, ok.exitCode());
        assertTrue(ok.output().contains("drained-output"));

        ExecutionResult timedOut = DockerSandboxExecutor.runProcess(
                List.of(javaBin, "-cp", classpath, ProcessHelper.class.getName(), "slow"),
                Duration.ofMillis(400)
        );
        assertTrue(timedOut.timedOut());
        assertEquals(-1, timedOut.exitCode());
        assertTrue(timedOut.output().contains("drained-before-timeout"));
    }

    public static final class ProcessHelper {
        public static void main(String[] args) throws InterruptedException {
            if ("fast".equals(args[0])) {
                System.out.println("drained-output");
                return;
            }
            System.out.println("drained-before-timeout");
            System.out.flush();
            Thread.sleep(10_000L);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceMillis(long delta) {
            millis.addAndGet(delta);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
        @Override public long millis() { return millis.get(); }
    }
}
