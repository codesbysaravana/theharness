package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.telemetry.Telemetry;
import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.agent.app.workspace.WorkspaceManager;

import java.nio.file.Files;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DockerSandboxExecutorTest {

    @TempDir
    Path tempDir;

    private SandboxSpec spec() {
        return new SandboxSpec("theharness-sandbox:latest", "none", "1g", "1.0", 256, tempDir);
    }

    @Test
    void theRunCommandCarriesAReadOnlyRootTmpfsMountsAndBothProfiles() throws Exception {
        Path profile = tempDir.resolve("seccomp.json");
        Files.writeString(profile, "{}");
        List<List<String>> commands = new ArrayList<>();

        DockerSandboxExecutor executor = new DockerSandboxExecutor(
                spec(),
                (cmd, timeout) -> {
                    commands.add(cmd);
                    if ("inspect".equals(cmd.get(1))) {
                        return new ExecutionResult(1, "Error: No such object", false);
                    }
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-1\n", false);
                    }
                    return new ExecutionResult(0, "ok", false);
                },
                Duration.ofSeconds(30),
                new MutableClock(1_000L),
                false,
                new SandboxHardening(profile.toString(), "theharness-sandbox", true, 1000)
        );

        executor.execute(SandboxExecutor.Request.of("run-42", executor.spec().workspaceRoot(), "ls",
                Duration.ofSeconds(10)));

        List<String> run = commands.stream().filter(c -> "run".equals(c.get(1))).findFirst().orElseThrow();
        assertTrue(run.contains("--read-only"), "the root filesystem must be read-only: " + run);
        assertTrue(run.contains("--security-opt"), "both profiles ride on --security-opt");
        assertTrue(run.contains("seccomp=" + profile), "the seccomp profile must be named: " + run);
        assertTrue(run.contains("apparmor=theharness-sandbox"), "the AppArmor profile must be named: " + run);
        // Every writable path outside the workspace has to be a tmpfs, or a build fails on a read-only root.
        assertTrue(run.contains("/tmp:rw,nosuid,nodev,size=256m"), "no tmpfs for /tmp: " + run);
        assertTrue(run.contains("/run:rw,nosuid,nodev,size=16m"), "no tmpfs for /run: " + run);
        assertTrue(run.contains("/var/tmp:rw,nosuid,nodev,size=64m"), "no tmpfs for /var/tmp: " + run);
        assertTrue(run.stream().anyMatch(a -> a.startsWith("/home/agent:rw,")), "no tmpfs for the home directory: " + run);
        // The workspace mount and the limits are still there.
        assertTrue(run.contains("--cap-drop") && run.contains("ALL"));
        assertTrue(run.stream().anyMatch(a -> a.startsWith("type=bind,source=")));
    }

    @Test
    void withoutHardeningTheRunCommandIsWhatItWasBefore() throws Exception {
        List<List<String>> commands = new ArrayList<>();
        DockerSandboxExecutor executor = new DockerSandboxExecutor(
                spec(),
                (cmd, timeout) -> {
                    commands.add(cmd);
                    if ("inspect".equals(cmd.get(1))) {
                        return new ExecutionResult(1, "Error: No such object", false);
                    }
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-1\n", false);
                    }
                    return new ExecutionResult(0, "ok", false);
                },
                Duration.ofSeconds(30),
                new MutableClock(1_000L),
                false,
                SandboxHardening.none()
        );

        executor.execute(SandboxExecutor.Request.of("run-42", executor.spec().workspaceRoot(), "ls",
                Duration.ofSeconds(10)));
        List<String> run = commands.stream().filter(c -> "run".equals(c.get(1))).findFirst().orElseThrow();
        assertFalse(run.contains("--read-only"));
        assertTrue(run.stream().noneMatch(a -> a.startsWith("seccomp=") || a.startsWith("apparmor=")));
    }

    @Test
    void aSeccompProfileThatIsNotThereStopsTheHarnessInsteadOfRunningUnconfined() {
        SandboxHardening missing = new SandboxHardening(tempDir.resolve("absent.json").toString(), null, true, 1000);
        IllegalStateException error = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, missing::validate);
        assertTrue(error.getMessage().contains("does not exist"), error.getMessage());
    }

    @Test
    void theShippedProfileIsCopiedToWhereTheContainerRuntimeCanReadIt() throws Exception {
        Path bundled = tempDir.resolve("bundled/seccomp.json");
        Files.createDirectories(bundled.getParent());
        Files.writeString(bundled, "{\"defaultAction\":\"SCMP_ACT_ERRNO\"}");
        Path target = tempDir.resolve("shared/sandbox/seccomp.json");

        new SandboxHardening(target.toString(), null, true, 1000).publishProfile(bundled);

        assertTrue(Files.exists(target), "the daemon cannot read the harness container's filesystem");
        assertEquals("{\"defaultAction\":\"SCMP_ACT_ERRNO\"}", Files.readString(target));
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

        ExecutionResult first = executor.execute(SandboxExecutor.Request.of("run-42", ws, "ls", Duration.ofSeconds(10)));
        assertEquals(0, first.exitCode());
        assertEquals(3, commands.size()); // inspect by name, docker run, docker exec
        assertEquals(1, executor.cachedContainerCount());

        // Second command reuses warm container with zero inspect/run calls
        clock.advanceMillis(10_000L);
        ExecutionResult second = executor.execute(SandboxExecutor.Request.of("run-42", ws, "pwd", Duration.ofSeconds(10)));
        assertEquals(0, second.exitCode());
        assertEquals(4, commands.size());
        assertExecCommand(commands.get(3), "cid-1", "pwd");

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
        ExecutionResult third = executor.execute(SandboxExecutor.Request.of("run-42", ws, "cat out.txt", Duration.ofSeconds(10)));
        assertEquals(0, third.exitCode());
        assertEquals(2, createdCount.get());
        assertExecCommand(commands.get(7), "cid-2", "cat out.txt");
    }

    @Test
    void neverHoldsMoreContainersThanTheCapAndFreesASlotWhenOneIsReleased() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger removed = new AtomicInteger();

        DockerSandboxExecutor executor = new DockerSandboxExecutor(
                spec(),
                (cmd, timeout, onChunk, onKill, isCancelled) -> {
                    if ("inspect".equals(cmd.get(1))) {
                        return new ExecutionResult(1, "Error: No such object", false);
                    }
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-" + created.incrementAndGet() + "\n", false);
                    }
                    if ("rm".equals(cmd.get(1))) {
                        removed.incrementAndGet();
                    }
                    return new ExecutionResult(0, "ok", false);
                },
                Duration.ofSeconds(30),
                new MutableClock(1_000L),
                false,
                2,
                Duration.ofMillis(400)
        );

        assertEquals(0, executor.execute(SandboxExecutor.Request.of("run-a", workspaces.ensureWorkspace("run-a"), "true", Duration.ofSeconds(5))).exitCode());
        assertEquals(0, executor.execute(SandboxExecutor.Request.of("run-b", workspaces.ensureWorkspace("run-b"), "true", Duration.ofSeconds(5))).exitCode());
        assertEquals(2, executor.liveContainers());

        // The cap is full: a third run waits, then its tool call fails with a clear reason and no container is made.
        ExecutionResult refused = executor.execute(SandboxExecutor.Request.of("run-c", workspaces.ensureWorkspace("run-c"), "true", Duration.ofSeconds(5)));
        assertEquals(-1, refused.exitCode());
        assertTrue(refused.output().contains("no sandbox slot free"), refused.output());
        assertEquals(2, created.get());
        assertEquals(2, executor.liveContainers());

        // A second command on a run that already has a container is not counted twice.
        assertEquals(0, executor.execute(SandboxExecutor.Request.of("run-a", workspaces.ensureWorkspace("run-a"), "true", Duration.ofSeconds(5))).exitCode());
        assertEquals(2, executor.liveContainers());

        // Releasing a run frees its slot for the waiting run.
        executor.release("run-a");
        assertEquals(1, executor.liveContainers());
        assertEquals(0, executor.execute(SandboxExecutor.Request.of("run-c", workspaces.ensureWorkspace("run-c"), "true", Duration.ofSeconds(5))).exitCode());
        assertEquals(3, created.get());
        assertEquals(2, executor.liveContainers());
    }

    @Test
    void aRunWaitingForASlotGetsItTheMomentAnotherRunReleases() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        AtomicInteger created = new AtomicInteger();
        DockerSandboxExecutor executor = new DockerSandboxExecutor(
                spec(),
                (cmd, timeout, onChunk, onKill, isCancelled) -> {
                    if ("inspect".equals(cmd.get(1))) {
                        return new ExecutionResult(1, "Error: No such object", false);
                    }
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-" + created.incrementAndGet() + "\n", false);
                    }
                    return new ExecutionResult(0, "ok", false);
                },
                Duration.ofSeconds(30),
                new MutableClock(1_000L),
                false,
                1,
                Duration.ofSeconds(10)
        );
        executor.execute(SandboxExecutor.Request.of("run-a", workspaces.ensureWorkspace("run-a"), "true", Duration.ofSeconds(5)));

        AtomicReference<ExecutionResult> waiter = new AtomicReference<>();
        AtomicLong waitedMs = new AtomicLong();
        Thread t = new Thread(() -> {
            try {
                waiter.set(executor.execute(new SandboxExecutor.Request("run-b", workspaces.ensureWorkspace("run-b"), "true", Duration.ofSeconds(5),
                        chunk -> {}, SandboxExecutor.CancelControl.NONE, ref -> {}, waitedMs::addAndGet, null)));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        t.start();
        awaitParked(t);
        // Parked in the permit wait, so the wait it reports is already far past the millisecond the
        // number is rounded to. The old shape slept a fixed 300 ms and then asserted the measured
        // wait was at least 250 ms, which a runner that started the thread late turned into a
        // failure about the runner.
        Thread.sleep(50L);
        assertEquals(null, waiter.get(), "still waiting while the only slot is taken");
        executor.release("run-a");
        t.join(5_000);
        assertEquals(0, waiter.get().exitCode());
        assertEquals(1, executor.liveContainers());
        assertTrue(waitedMs.get() > 0L, "the wait is reported, got " + waitedMs.get() + " ms");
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
                executor.execute(SandboxExecutor.Request.of("run-busy", ws, "sleep 5", Duration.ofSeconds(10)));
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

        executor.execute(SandboxExecutor.Request.of("run-wake", ws, "first", Duration.ofSeconds(10)));
        commands.clear();

        ExecutionResult second = executor.execute(SandboxExecutor.Request.of("run-wake", ws, "second", Duration.ofSeconds(10)));
        assertEquals(0, second.exitCode());
        assertExecCommand(commands.get(0), "cid-1", "second");
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "cid-1"), commands.get(1));
        assertEquals(List.of("docker", "start", "cid-1"), commands.get(2));
        assertExecCommand(commands.get(3), "cid-1", "second");
    }

    @Test
    void streamsStdoutAndKillsProcessGroupOnCancel() throws Exception {
        List<List<String>> commands = new ArrayList<>();
        List<String> chunks = new ArrayList<>();
        AtomicReference<Runnable> cancelHook = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        Path ws = workspaces.ensureWorkspace("run-cancel");

        DockerSandboxExecutor executor = new DockerSandboxExecutor(
                spec(),
                (cmd, timeout, onChunk, onKill, isCancelled) -> {
                    commands.add(cmd);
                    if ("inspect".equals(cmd.get(1))) {
                        return new ExecutionResult(1, "", false);
                    }
                    if ("run".equals(cmd.get(1))) {
                        return new ExecutionResult(0, "cid-cancel", false);
                    }
                    if ("exec".equals(cmd.get(1)) && cmd.size() > 3 && "setsid".equals(cmd.get(3))) {
                        onChunk.accept("tick-1\n");
                        cancelled.set(true);
                        if (cancelHook.get() != null) {
                            cancelHook.get().run();
                        }
                        return new ExecutionResult(-1, "tick-1\n", false, true);
                    }
                    return new ExecutionResult(0, "", false);
                },
                Duration.ofSeconds(30),
                Clock.systemUTC(),
                false
        );

        ExecutionResult result = executor.execute(new SandboxExecutor.Request(
                "run-cancel",
                ws,
                "while true; do sleep 1; done",
                Duration.ofSeconds(10),
                chunks::add,
                new SandboxExecutor.CancelControl() {
                    @Override public boolean isCancelled() { return cancelled.get(); }
                    @Override public void onCancel(Runnable hook) { cancelHook.set(hook); }
                },
                null,
                null,
                null
        ));

        assertTrue(result.cancelled());
        assertEquals(List.of("tick-1\n"), chunks);
        assertTrue(commands.stream().anyMatch(cmd ->
                "exec".equals(cmd.get(1)) && cmd.contains("sh") && cmd.get(cmd.size() - 1).contains("kill -TERM -")));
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

    /**
     * docker exec hands back what the exec'd process produced before that process exits. docker makes
     * that process a process group leader, and a bare {@code setsid} called by a leader forks and
     * leaves its parent to exit 0 at once, so the process docker watches is gone while the command is
     * still running: output printed after that point is dropped and the exit code is always 0. This
     * runs the command the executor really builds, against a stand-in for docker that ends the stream
     * the same way.
     */
    @Test
    void keepsWhatACommandPrintsAfterItSleeps() throws Exception {
        Path fakeDocker = tempDir.resolve("docker");
        Files.writeString(fakeDocker, """
                #!/bin/sh
                # docker exec: the exec'd process starts as its own process-group leader, and the
                # stream ends when that process exits, not when anything it left behind does.
                shift 2
                out=$(mktemp)
                setsid "$@" > "$out" 2>&1 &
                child=$!
                wait $child
                status=$?
                cat "$out"
                exit $status
                """);
        assertTrue(fakeDocker.toFile().setExecutable(true), "could not make the docker stand-in executable");

        List<String> command = new ArrayList<>(DockerSandboxExecutor.execCommand(
                "cid-1", tempDir.resolve("pgid").toString(), "sleep 2; echo late-marker; exit 3"));
        command.set(0, fakeDocker.toString());

        ExecutionResult result = DockerSandboxExecutor.runProcess(
                command, Duration.ofSeconds(30), chunk -> {}, () -> {}, () -> false);

        assertTrue(result.output().contains("late-marker"),
                "a command's output printed after it slept was dropped, was:\n" + result.output());
        assertEquals(3, result.exitCode(), "the command's own exit code, output was:\n" + result.output());
    }

    @Test
    void runProcessDrainsOutputOnCallingThreadAndSupportsCancel() throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");

        ExecutionResult ok = DockerSandboxExecutor.runProcess(
                List.of(javaBin, "-cp", classpath, ProcessHelper.class.getName(), "fast"),
                Duration.ofSeconds(10),
                chunk -> {},
                () -> {},
                () -> false
        );
        assertFalse(ok.timedOut());
        assertFalse(ok.cancelled());
        assertEquals(0, ok.exitCode());
        assertTrue(ok.output().contains("drained-output"));

        ExecutionResult timedOut = DockerSandboxExecutor.runProcess(
                List.of(javaBin, "-cp", classpath, ProcessHelper.class.getName(), "slow"),
                Duration.ofMillis(400),
                chunk -> {},
                () -> {},
                () -> false
        );
        assertTrue(timedOut.timedOut());
        assertEquals(-1, timedOut.exitCode());
        assertTrue(timedOut.output().contains("drained-before-timeout"));

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean killInvoked = new AtomicBoolean(false);
        List<String> streamed = new ArrayList<>();
        ExecutionResult cancelledRes = DockerSandboxExecutor.runProcess(
                List.of(javaBin, "-cp", classpath, ProcessHelper.class.getName(), "slow"),
                Duration.ofSeconds(10),
                chunk -> {
                    streamed.add(chunk);
                    if (chunk.contains("drained-before-timeout")) {
                        cancelled.set(true);
                    }
                },
                () -> killInvoked.set(true),
                cancelled::get
        );
        assertTrue(cancelledRes.cancelled());
        assertTrue(killInvoked.get());
        assertTrue(String.join("", streamed).contains("drained-before-timeout"));
    }

    private static void assertExecCommand(List<String> cmd, String containerRef, String shellCommand) {
        assertEquals("docker", cmd.get(0));
        assertEquals("exec", cmd.get(1));
        assertEquals(containerRef, cmd.get(2));
        assertEquals("setsid", cmd.get(3));
        assertEquals(shellCommand, cmd.get(cmd.size() - 1));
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

    /** Waits until the thread is parked on something, so no test has to guess how long that takes. */
    private static void awaitParked(Thread thread) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (thread.isAlive() && System.currentTimeMillis() < deadline) {
            Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                return;
            }
            Thread.sleep(5L);
        }
    }

    @Test
    void startingAContainerIsItsOwnSpanUnderTheToolCallThatNeededIt() throws Exception {
        Path profile = tempDir.resolve("seccomp.json");
        Files.writeString(profile, "{}");

        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        GlobalOpenTelemetry.resetForTest();
        GlobalOpenTelemetry.set(OpenTelemetrySdk.builder().setTracerProvider(provider).build());
        try {
            DockerSandboxExecutor executor = new DockerSandboxExecutor(
                    spec(),
                    (cmd, timeout) -> {
                        if ("inspect".equals(cmd.get(1))) {
                            return new ExecutionResult(1, "Error: No such object", false);
                        }
                        if ("run".equals(cmd.get(1))) {
                            return new ExecutionResult(0, "cid-1\n", false);
                        }
                        return new ExecutionResult(0, "ok", false);
                    },
                    Duration.ofSeconds(30),
                    new MutableClock(1_000L),
                    false,
                    new SandboxHardening(profile.toString(), "theharness-sandbox", true, 1000)
            );

            Span parent = Telemetry.tracer().spanBuilder("tool.call").startSpan();
            try (var ignored = parent.makeCurrent()) {
                executor.execute(SandboxExecutor.Request.of("run-77", executor.spec().workspaceRoot(), "ls",
                        Duration.ofSeconds(10)));
            } finally {
                parent.end();
            }

            SpanData sandbox = exporter.getFinishedSpanItems().stream()
                    .filter(s -> s.getName().equals("sandbox.start"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("no sandbox.start span: " + exporter.getFinishedSpanItems()));
            assertEquals("docker", sandbox.getAttributes().get(Telemetry.SANDBOX_BACKEND));
            assertEquals(Boolean.TRUE, sandbox.getAttributes().get(Telemetry.SANDBOX_COLD_START));
            assertEquals("run-77", sandbox.getAttributes().get(Telemetry.RUN_ID));
            assertEquals(parent.getSpanContext().getSpanId(), sandbox.getParentSpanId());
        } finally {
            GlobalOpenTelemetry.resetForTest();
        }
    }
}
