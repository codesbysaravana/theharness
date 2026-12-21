package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KubernetesSandboxExecutorTest {

    @TempDir
    Path tempDir;

    private SandboxSpec spec() {
        return new SandboxSpec("registry.example/theharness-sandbox:1", "none", "1g", "1.0", 256, tempDir.resolve("data/workspaces"));
    }

    private KubernetesSandboxExecutor.Options options() {
        return new KubernetesSandboxExecutor.Options(
                "theharness",
                "",
                "harness-data",
                tempDir.resolve("data"),
                "ip-10-42-0-7",
                "kubectl",
                1000,
                Duration.ofSeconds(30),
                4,
                Duration.ofSeconds(5)
        );
    }

    /** Records every kubectl call and answers the ones the executor depends on. */
    private static class FakeKubectl implements KubernetesSandboxExecutor.Kubectl {
        final List<List<String>> calls = new ArrayList<>();
        final AtomicInteger applies = new AtomicInteger();
        String phase = "NotFound";
        int execExit = 0;
        String execOutput = "ok\n";
        String waitExit = "0";
        String deleted;

        @Override
        public ExecutionResult run(
                List<String> command,
                Duration timeout,
                java.util.function.Consumer<String> onOutputChunk,
                Runnable onKill,
                java.util.function.BooleanSupplier isCancelled
        ) {
            calls.add(command);
            String verb = command.get(3);
            switch (verb) {
                case "get":
                    if (command.contains("jsonpath={.status.phase}")) {
                        return new ExecutionResult(phase.equals("NotFound") ? 1 : 0, phase.equals("NotFound") ? "" : phase, false);
                    }
                    return new ExecutionResult(0, "", false);
                case "apply":
                    applies.incrementAndGet();
                    phase = "Pending";
                    return new ExecutionResult(0, "pod/created", false);
                case "create":
                    if (!"NotFound".equals(phase)) {
                        return new ExecutionResult(1, "Error from server (AlreadyExists): pods \"x\" already exists", false);
                    }
                    applies.incrementAndGet();
                    phase = "Pending";
                    return new ExecutionResult(0, "pod/created", false);
                case "wait":
                    phase = "Running";
                    return new ExecutionResult("0".equals(waitExit) ? 0 : 1, "", false);
                case "exec":
                    if (command.contains("kill -TERM")) {
                        return new ExecutionResult(0, "", false);
                    }
                    onOutputChunk.accept(execOutput);
                    return new ExecutionResult(execExit, execOutput, false);
                case "delete":
                    deleted = command.get(5);
                    phase = "NotFound";
                    return new ExecutionResult(0, "deleted", false);
                default:
                    return new ExecutionResult(0, "", false);
            }
        }
    }

    private static final class MutableClock extends Clock {
        private long millis;

        MutableClock(long start) {
            this.millis = start;
        }

        void advanceMillis(long delta) {
            millis += delta;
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
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public long millis() {
            return millis;
        }
    }

    private KubernetesSandboxExecutor executor(FakeKubectl kubectl, MutableClock clock) {
        return new KubernetesSandboxExecutor(spec(), options(), kubectl, Duration.ofSeconds(30), clock, false);
    }

    @Test
    void createsOnePodPerRunAndReusesItForTheNextCommand() throws Exception {
        FakeKubectl kubectl = new FakeKubectl();
        MutableClock clock = new MutableClock(1_000L);
        KubernetesSandboxExecutor executor = executor(kubectl, clock);
        Path workspace = Files.createDirectories(tempDir.resolve("data/workspaces/conversations/c-1"));

        ExecutionResult first = executor.execute(SandboxExecutor.Request.of("run-1", workspace, "ls", Duration.ofSeconds(5)));
        assertEquals(0, first.exitCode());
        assertEquals(1, kubectl.applies.get(), "one pod created");
        assertEquals(1, executor.cachedPodCount());

        long execsBefore = kubectl.calls.stream().filter(c -> c.get(3).equals("exec")).count();
        ExecutionResult second = executor.execute(SandboxExecutor.Request.of("run-1", workspace, "pwd", Duration.ofSeconds(5)));
        assertEquals(0, second.exitCode());
        assertEquals(1, kubectl.applies.get(), "warm pod, no second apply");
        long execsAfter = kubectl.calls.stream().filter(c -> c.get(3).equals("exec")).count();
        assertEquals(execsBefore + 1, execsAfter, "the second command is one exec");
    }

    @Test
    void adoptsAPodThatSurvivedARestartInsteadOfCreatingAnother() throws Exception {
        FakeKubectl kubectl = new FakeKubectl();
        kubectl.phase = "Running";
        KubernetesSandboxExecutor executor = executor(kubectl, new MutableClock(1_000L));
        Path workspace = Files.createDirectories(tempDir.resolve("data/workspaces/conversations/c-2"));

        ExecutionResult result = executor.execute(SandboxExecutor.Request.of("run-2", workspace, "ls", Duration.ofSeconds(5)));

        assertEquals(0, result.exitCode());
        assertEquals(0, kubectl.applies.get(), "an existing Running pod is adopted");
        assertEquals(1, executor.cachedPodCount());
    }

    @Test
    void replacesAPodThatIsNoLongerRunnable() throws Exception {
        FakeKubectl kubectl = new FakeKubectl();
        kubectl.phase = "Failed";
        KubernetesSandboxExecutor executor = executor(kubectl, new MutableClock(1_000L));
        Path workspace = Files.createDirectories(tempDir.resolve("data/workspaces/conversations/c-3"));

        ExecutionResult result = executor.execute(SandboxExecutor.Request.of("run-3", workspace, "ls", Duration.ofSeconds(5)));

        assertEquals(0, result.exitCode());
        assertEquals(1, kubectl.applies.get(), "the dead pod is replaced");
        assertTrue(kubectl.calls.stream().anyMatch(c -> c.get(3).equals("delete")), "and deleted first");
    }

    @Test
    void aPodThatNeverBecomesReadyFailsTheCommandWithTheReason() throws Exception {
        FakeKubectl kubectl = new FakeKubectl();
        kubectl.waitExit = "1";
        KubernetesSandboxExecutor executor = executor(kubectl, new MutableClock(1_000L));
        Path workspace = Files.createDirectories(tempDir.resolve("data/workspaces/conversations/c-4"));

        Exception error = assertThrows(java.io.IOException.class, () ->
                executor.execute(SandboxExecutor.Request.of("run-4", workspace, "ls", Duration.ofSeconds(5))));
        assertTrue(error.getMessage().contains("did not become ready"), error.getMessage());
    }

    @Test
    void releaseDeletesThePodAndGivesTheSlotBack() throws Exception {
        FakeKubectl kubectl = new FakeKubectl();
        KubernetesSandboxExecutor executor = executor(kubectl, new MutableClock(1_000L));
        Path workspace = Files.createDirectories(tempDir.resolve("data/workspaces/conversations/c-5"));

        executor.execute(SandboxExecutor.Request.of("run-5", workspace, "ls", Duration.ofSeconds(5)));
        assertEquals(1, executor.livePods());

        executor.release("run-5");

        assertEquals(0, executor.livePods());
        assertEquals(0, executor.cachedPodCount());
        assertEquals(KubernetesSandboxExecutor.podNameFor("run-5"), kubectl.deleted);
    }

    @Test
    void sweepDeletesPodsWhoseRunIsGoneAndKeepsLiveOnes() {
        FakeKubectl kubectl = new FakeKubectl() {
            @Override
            public ExecutionResult run(
                    List<String> command,
                    Duration timeout,
                    java.util.function.Consumer<String> onOutputChunk,
                    Runnable onKill,
                    java.util.function.BooleanSupplier isCancelled
            ) {
                if (command.get(3).equals("get")) {
                    calls.add(command);
                    return new ExecutionResult(0, "theharness-dead-1\tdead-1\ntheharness-live-2\tlive-2\n", false);
                }
                return super.run(command, timeout, onOutputChunk, onKill, isCancelled);
            }
        };
        KubernetesSandboxExecutor executor = executor(kubectl, new MutableClock(1_000L));

        int removed = executor.sweepOrphans(Set.of("live-2"));

        assertEquals(1, removed);
        assertTrue(kubectl.calls.stream().anyMatch(c -> c.get(3).equals("delete") && c.contains("theharness-dead-1")));
        assertFalse(kubectl.calls.stream().anyMatch(c -> c.get(3).equals("delete") && c.contains("theharness-live-2")));
    }

    @Test
    void theManifestHasNoTokenAndNoPrivileges() {
        KubernetesSandboxExecutor executor = executor(new FakeKubectl(), new MutableClock(1_000L));
        String manifest = executor.podManifest("theharness-run-9-abc", "run-9", "workspaces/conversations/c-9");

        assertTrue(manifest.contains("automountServiceAccountToken: false"), manifest);
        assertTrue(manifest.contains("privileged: false"), manifest);
        assertTrue(manifest.contains("drop: [\"ALL\"]"), manifest);
        assertTrue(manifest.contains("allowPrivilegeEscalation: false"), manifest);
        assertTrue(manifest.contains("runAsNonRoot: true"), manifest);
        assertTrue(manifest.contains("nodeName: ip-10-42-0-7"), manifest);
        assertTrue(manifest.contains("subPath: workspaces/conversations/c-9"), manifest);
        assertTrue(manifest.contains("mountPath: /workspace"), manifest);
        assertTrue(manifest.contains("memory: \"1Gi\""), manifest);
        assertTrue(manifest.contains("cpu: \"1\""), manifest);
        assertTrue(manifest.contains("claimName: harness-data"), manifest);
    }

    @Test
    void aReadOnlyRootComesWithAWritableTmpAndHomeAndTheWorkspaceStaysAClaim() {
        KubernetesSandboxExecutor executor = new KubernetesSandboxExecutor(
                spec(), options(), new FakeKubectl(), Duration.ofSeconds(30), new MutableClock(1_000L), false,
                new SandboxHardening(null, null, true, 1000));
        String manifest = executor.podManifest("theharness-run-9-abc", "run-9", "workspaces/conversations/c-9");

        assertTrue(manifest.contains("readOnlyRootFilesystem: true"), manifest);
        for (String path : List.of("/tmp", "/run", "/var/tmp", "/home/agent")) {
            assertTrue(manifest.contains("mountPath: " + path), "no writable mount for " + path + ": " + manifest);
        }
        assertTrue(manifest.contains("claimName: harness-data"), manifest);
        assertTrue(manifest.contains("sizeLimit: 256Mi"), manifest);
        // The runtime's own seccomp profile, which is the one every node has.
        assertTrue(manifest.contains("seccompProfile:\n      type: RuntimeDefault"), manifest);
    }

    @Test
    void anAppArmorProfileBecomesThePodAnnotationAndABareNameIsANodeLocalProfile() {
        KubernetesSandboxExecutor executor = new KubernetesSandboxExecutor(
                spec(), options(), new FakeKubectl(), Duration.ofSeconds(30), new MutableClock(1_000L), false,
                new SandboxHardening(null, "theharness-sandbox", true, 1000));
        String manifest = executor.podManifest("theharness-run-9-abc", "run-9", "workspaces/conversations/c-9");

        assertTrue(manifest.contains("container.apparmor.security.beta.kubernetes.io/sandbox: localhost/theharness-sandbox"),
                manifest);
        assertEquals("unconfined", KubernetesSandboxExecutor.appArmorValue("unconfined"));
        assertEquals("runtime/default", KubernetesSandboxExecutor.appArmorValue("runtime/default"));
    }

    @Test
    void workspaceOutsideTheClaimIsRefused() {
        KubernetesSandboxExecutor executor = executor(new FakeKubectl(), new MutableClock(1_000L));
        assertThrows(IllegalArgumentException.class,
                () -> executor.workspaceSubPath(Path.of("/somewhere/else/workspace")));
    }

    @Test
    void podNamesAreStableAndDnsSafe() {
        String name = KubernetesSandboxExecutor.podNameFor("Run_01ABC.def");
        assertEquals(name, KubernetesSandboxExecutor.podNameFor("Run_01ABC.def"));
        assertTrue(name.matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?"), name);
        assertTrue(name.length() <= 63, name);
        assertFalse(name.equals(KubernetesSandboxExecutor.podNameFor("Run_01ABC.deg")));
    }

    @Test
    void quantitiesMeanWhatTheySay() {
        assertEquals("1Gi", KubernetesSandboxExecutor.memoryQuantity("1g"));
        assertEquals("512Mi", KubernetesSandboxExecutor.memoryQuantity("512m"));
        assertEquals("2Gi", KubernetesSandboxExecutor.memoryQuantity("2Gi"));
        assertEquals("1", KubernetesSandboxExecutor.cpuQuantity("1.0"));
        assertEquals("500m", KubernetesSandboxExecutor.cpuQuantity("0.5"));
        assertEquals("2", KubernetesSandboxExecutor.cpuQuantity("2"));
        assertEquals("250m", KubernetesSandboxExecutor.cpuQuantity("250m"));
    }

    @Test
    void idlePodsAreReapedAndTheirSlotsFreed() throws Exception {
        FakeKubectl kubectl = new FakeKubectl();
        MutableClock clock = new MutableClock(1_000L);
        KubernetesSandboxExecutor executor = executor(kubectl, clock);
        Path workspace = Files.createDirectories(tempDir.resolve("data/workspaces/conversations/c-6"));

        executor.execute(SandboxExecutor.Request.of("run-6", workspace, "ls", Duration.ofSeconds(5)));
        assertEquals(0, executor.evictIdle(), "still warm");

        clock.advanceMillis(31_000L);
        assertEquals(1, executor.evictIdle(), "past the idle TTL");
        assertEquals(0, executor.livePods());
        assertEquals(0, executor.cachedPodCount());
    }
}
