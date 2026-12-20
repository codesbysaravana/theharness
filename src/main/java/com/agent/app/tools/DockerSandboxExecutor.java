package com.agent.app.tools;

import com.agent.app.telemetry.Telemetry;
import io.opentelemetry.api.trace.Span;

import com.agent.app.config.Config;
import com.agent.app.metrics.HarnessMetrics;
import com.agent.app.workspace.WorkspaceManager;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Docker-backed {@link SandboxExecutor} that caches warm containers per run, isolates commands in
 * their own process group for timeout/cancel cleanup, streams output chunks, and reaps idle
 * containers after an idle TTL while leaving the host workspace volume untouched.
 */
public final class DockerSandboxExecutor implements SandboxExecutor {

    /** Label that marks a container as ours, so the startup sweep never touches anyone else's. */
    static final String APP_LABEL = "app=theharness";

    private static final Duration SETUP_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration REAP_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration KILL_TIMEOUT = Duration.ofSeconds(5);

    @FunctionalInterface
    interface CommandExecutor {
        ExecutionResult execute(
                List<String> command,
                Duration timeout,
                Consumer<String> onOutputChunk,
                Runnable onKill,
                BooleanSupplier isCancelled
        ) throws IOException, InterruptedException;

        default ExecutionResult executeSimple(List<String> command, Duration timeout)
                throws IOException, InterruptedException {
            return execute(command, timeout, chunk -> {}, () -> {}, () -> false);
        }
    }

    @FunctionalInterface
    interface SimpleCommandExecutor {
        ExecutionResult execute(List<String> command, Duration timeout) throws IOException, InterruptedException;
    }

    private static final class ContainerSlot {
        final ReentrantLock lock = new ReentrantLock();
        String containerRef;
        long lastUsedAt;
        int inFlight;
        /** True while this slot counts against the live-container limit. */
        boolean holdsPermit;
    }

    private final SandboxSpec spec;
    private final CommandExecutor executor;
    private final Duration idleTtl;
    private final Clock clock;
    private final ConcurrentHashMap<String, ContainerSlot> slots = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaperScheduler;
    private final int maxContainers;
    private final Duration permitWait;
    private final Semaphore containerPermits;
    private final SandboxHardening hardening;

    public DockerSandboxExecutor() {
        this(
                SandboxSpec.fromConfig(),
                DockerSandboxExecutor::runProcess,
                Config.getSandboxIdleTtl(),
                Clock.systemUTC(),
                true
        );
    }

    public DockerSandboxExecutor(SandboxSpec spec, Duration idleTtl) {
        this(spec, DockerSandboxExecutor::runProcess, idleTtl, Clock.systemUTC(), true);
    }

    DockerSandboxExecutor(
            SandboxSpec spec,
            SimpleCommandExecutor simpleExecutor,
            Duration idleTtl,
            Clock clock,
            boolean startBackgroundReaper
    ) {
        this(
                spec,
                (cmd, timeout, onChunk, onKill, isCancelled) -> {
                    ExecutionResult result = simpleExecutor.execute(cmd, timeout);
                    if (result.output() != null && !result.output().isEmpty()) {
                        onChunk.accept(result.output());
                    }
                    if ((result.timedOut() || isCancelled.getAsBoolean()) && onKill != null) {
                        onKill.run();
                    }
                    return result;
                },
                idleTtl,
                clock,
                startBackgroundReaper
        );
    }

    DockerSandboxExecutor(
            SandboxSpec spec,
            CommandExecutor executor,
            Duration idleTtl,
            Clock clock,
            boolean startBackgroundReaper
    ) {
        this(spec, executor, idleTtl, clock, startBackgroundReaper,
                Config.getMaxSandboxContainers(), Config.getSandboxPermitWait(),
                SandboxHardening.fromConfig());
    }

    DockerSandboxExecutor(
            SandboxSpec spec,
            SimpleCommandExecutor simpleExecutor,
            Duration idleTtl,
            Clock clock,
            boolean startBackgroundReaper,
            SandboxHardening hardening
    ) {
        this(
                spec,
                (cmd, timeout, onChunk, onKill, isCancelled) -> {
                    ExecutionResult result = simpleExecutor.execute(cmd, timeout);
                    if (result.output() != null && !result.output().isEmpty()) {
                        onChunk.accept(result.output());
                    }
                    if ((result.timedOut() || isCancelled.getAsBoolean()) && onKill != null) {
                        onKill.run();
                    }
                    return result;
                },
                idleTtl,
                clock,
                startBackgroundReaper,
                hardening
        );
    }

    DockerSandboxExecutor(
            SandboxSpec spec,
            CommandExecutor executor,
            Duration idleTtl,
            Clock clock,
            boolean startBackgroundReaper,
            SandboxHardening hardening
    ) {
        this(spec, executor, idleTtl, clock, startBackgroundReaper,
                Config.getMaxSandboxContainers(), Config.getSandboxPermitWait(), hardening);
    }

    DockerSandboxExecutor(
            SandboxSpec spec,
            CommandExecutor executor,
            Duration idleTtl,
            Clock clock,
            boolean startBackgroundReaper,
            int maxContainers,
            Duration permitWait
    ) {
        this(spec, executor, idleTtl, clock, startBackgroundReaper, maxContainers, permitWait,
                SandboxHardening.fromConfig());
    }

    DockerSandboxExecutor(
            SandboxSpec spec,
            CommandExecutor executor,
            Duration idleTtl,
            Clock clock,
            boolean startBackgroundReaper,
            int maxContainers,
            Duration permitWait,
            SandboxHardening hardening
    ) {
        this.hardening = Objects.requireNonNull(hardening, "hardening must not be null")
                .publishProfile(Config.getSandboxBuildDir().resolve("seccomp.json"));
        this.hardening.validate();
        if (maxContainers < 1) {
            throw new IllegalArgumentException("maxContainers must be at least 1");
        }
        this.maxContainers = maxContainers;
        this.permitWait = Objects.requireNonNull(permitWait, "permitWait must not be null");
        this.containerPermits = new Semaphore(maxContainers, true);
        this.spec = Objects.requireNonNull(spec, "spec must not be null");
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
        this.idleTtl = Objects.requireNonNull(idleTtl, "idleTtl must not be null");
        if (idleTtl.isNegative() || idleTtl.isZero()) {
            throw new IllegalArgumentException("idleTtl must be positive");
        }
        this.clock = Objects.requireNonNull(clock, "clock must not be null");

        if (startBackgroundReaper) {
            long intervalMs = Math.max(1_000L, Math.min(10_000L, idleTtl.toMillis() / 2));
            this.reaperScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sandbox-idle-reaper");
                t.setDaemon(true);
                return t;
            });
            this.reaperScheduler.scheduleAtFixedRate(
                    this::evictIdleQuietly,
                    intervalMs,
                    intervalMs,
                    TimeUnit.MILLISECONDS
            );
        } else {
            this.reaperScheduler = null;
        }
    }

    public SandboxSpec spec() {
        return spec;
    }

    @Override
    public ExecutionResult execute(Request request) throws IOException, InterruptedException {
        Objects.requireNonNull(request.workspace(), "workspace must not be null");
        Objects.requireNonNull(request.command(), "command must not be null");
        Objects.requireNonNull(request.timeout(), "timeout must not be null");
        Consumer<String> chunkSink = request.onOutputChunk();
        CancelControl cancel = request.cancelControl();
        Consumer<String> readySink = request.onSandboxReady();
        String command = request.command();
        Duration timeout = request.timeout();
        Path workspace = request.workspace();
        String validRunId = WorkspaceManager.validateRunId(request.runId());

        if (cancel.isCancelled()) {
            return new ExecutionResult(-1, "", false, true);
        }

        ContainerSlot slot = slots.compute(validRunId, (k, existing) -> {
            ContainerSlot s = existing != null ? existing : new ContainerSlot();
            s.inFlight++;
            return s;
        });

        try {
            slot.lock.lock();
            try {
                if (slot.containerRef != null && !slot.containerRef.isBlank()) {
                    // A container this process already used is ready now, before the command runs.
                    readySink.accept(slot.containerRef);
                    ExecutionResult direct = execInContainer(
                            slot.containerRef, command, timeout, chunkSink, cancel
                    );
                    if (direct.timedOut() || direct.cancelled() || !isContainerUnavailable(direct)) {
                        return direct;
                    }
                }

                if (cancel.isCancelled()) {
                    return new ExecutionResult(-1, "", false, true);
                }

                if (!slot.holdsPermit) {
                    long waitStart = System.nanoTime();
                    boolean gotSlot = acquirePermit(cancel);
                    long waitedMs = (System.nanoTime() - waitStart) / 1_000_000L;
                    if (waitedMs > 0L) {
                        request.onSlotWait().accept(waitedMs);
                    }
                    if (!gotSlot) {
                        if (cancel.isCancelled()) {
                            return new ExecutionResult(-1, "", false, true);
                        }
                        return new ExecutionResult(-1,
                                "Error: no sandbox slot free after " + permitWait.toSeconds() + "s, "
                                        + maxContainers + " containers are live (MAX_SANDBOX_CONTAINERS). Try again shortly.",
                                false);
                    }
                    slot.holdsPermit = true;
                }

                String containerRef;
                long containerStart = System.nanoTime();
                // Its own span because this is the number a run's trace has to make visible: at a
                // hundred concurrent runs a cold container is tens of seconds against under two warm.
                Span sandboxSpan = Telemetry.start("sandbox.start", Span.current());
                sandboxSpan.setAttribute(Telemetry.SANDBOX_BACKEND, "docker");
                sandboxSpan.setAttribute(Telemetry.SANDBOX_COLD_START, true);
                sandboxSpan.setAttribute(Telemetry.RUN_ID, validRunId);
                try {
                    containerRef = ensureContainer(validRunId, workspace, slot.containerRef);
                } catch (IOException | InterruptedException | RuntimeException e) {
                    releasePermit(slot);
                    Telemetry.markError(sandboxSpan, e);
                    throw e;
                } finally {
                    // Creation or waking up a stopped container, whichever this run needed. A run that
                    // reused a live container never reaches here, which is the point: this is the
                    // startup a run pays for.
                    HarnessMetrics.sandboxStartup(java.time.Duration.ofNanos(System.nanoTime() - containerStart));
                    sandboxSpan.end();
                }
                slot.containerRef = containerRef;
                readySink.accept(containerRef);
                return execInContainer(containerRef, command, timeout, chunkSink, cancel);
            } finally {
                slot.lock.unlock();
            }
        } finally {
            slots.computeIfPresent(validRunId, (k, s) -> {
                s.inFlight = Math.max(0, s.inFlight - 1);
                s.lastUsedAt = clock.millis();
                return s;
            });
        }
    }

    @Override
    public void release(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        ContainerSlot removed = slots.remove(runId);
        if (removed != null && removed.containerRef != null && !removed.containerRef.isBlank()) {
            removeContainer(removed.containerRef);
        }
        if (removed != null) {
            releasePermit(removed);
        }
    }

    /** Containers this executor is holding a slot for right now. */
    public int liveContainers() {
        return maxContainers - containerPermits.availablePermits();
    }

    public int maxContainers() {
        return maxContainers;
    }

    /** Waits for a free container slot, polling so a cancelled run stops waiting. */
    private boolean acquirePermit(CancelControl cancel) throws InterruptedException {
        long deadline = System.nanoTime() + permitWait.toNanos();
        while (true) {
            if (cancel.isCancelled()) {
                return false;
            }
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return containerPermits.tryAcquire();
            }
            if (containerPermits.tryAcquire(Math.min(left, TimeUnit.MILLISECONDS.toNanos(250)), TimeUnit.NANOSECONDS)) {
                return true;
            }
        }
    }

    private void releasePermit(ContainerSlot slot) {
        synchronized (slot) {
            if (slot.holdsPermit) {
                slot.holdsPermit = false;
                containerPermits.release();
            }
        }
    }

    public int evictIdle() {
        long now = clock.millis();
        long ttlMs = idleTtl.toMillis();
        List<String> refsToRemove = new ArrayList<>();
        List<ContainerSlot> evictedSlots = new ArrayList<>();

        for (String runId : List.copyOf(slots.keySet())) {
            slots.computeIfPresent(runId, (k, slot) -> {
                if (slot.inFlight == 0 && (now - slot.lastUsedAt) >= ttlMs) {
                    if (slot.containerRef != null && !slot.containerRef.isBlank()) {
                        refsToRemove.add(slot.containerRef);
                    }
                    evictedSlots.add(slot);
                    return null;
                }
                return slot;
            });
        }

        int evicted = 0;
        for (String ref : refsToRemove) {
            if (removeContainer(ref)) {
                evicted++;
            }
        }
        evictedSlots.forEach(this::releasePermit);
        return evicted;
    }

    int cachedContainerCount() {
        return slots.size();
    }

    @Override
    public int sweepOrphans(Set<String> liveRunIds) {
        Set<String> live = liveRunIds == null ? Set.of() : liveRunIds;
        List<String> orphanRefs = new ArrayList<>();

        try {
            ExecutionResult listed = executor.executeSimple(
                    List.of(
                            "docker", "ps", "-a",
                            "--filter", "label=" + APP_LABEL,
                            "--format", "{{.ID}} {{.Names}}"
                    ),
                    REAP_TIMEOUT
            );
            if (listed.timedOut() || listed.exitCode() != 0) {
                System.err.println("Could not list sandbox containers: " + oneLine(listed.output()));
                return 0;
            }
            String output = listed.output() != null ? listed.output() : "";
            for (String line : output.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int space = trimmed.indexOf(' ');
                String containerId = space < 0 ? trimmed : trimmed.substring(0, space);
                String name = space < 0 ? "" : trimmed.substring(space + 1).trim();
                String runId = name.startsWith(SandboxSpec.CONTAINER_PREFIX)
                        ? name.substring(SandboxSpec.CONTAINER_PREFIX.length())
                        : name;
                if (!live.contains(runId)) {
                    orphanRefs.add(containerId);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception e) {
            System.err.println("Could not list sandbox containers: " + e.getMessage());
            return 0;
        }

        int removed = 0;
        for (String ref : orphanRefs) {
            if (removeContainer(ref)) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public void close() {
        if (reaperScheduler != null) {
            reaperScheduler.shutdownNow();
        }
        for (String runId : List.copyOf(slots.keySet())) {
            release(runId);
        }
    }

    private void evictIdleQuietly() {
        try {
            evictIdle();
        } catch (RuntimeException e) {
            System.err.println("Sandbox idle reaper failed: " + e.getMessage());
        }
    }

    /**
     * The docker exec that runs one command in a process group of its own, so a timeout or a cancel
     * can stop the command and everything it started.
     *
     * <p>{@code setsid -w} is load-bearing, not decoration. docker exec already starts the process as
     * its own process group leader, and {@code setsid} forks when its caller is one: without
     * {@code -w} the parent exits 0 the moment the command starts, docker exec reads that as the
     * command's own result and closes the stream, and everything the command prints after that point
     * is thrown away while the run is told exit_code 0. {@code -w} makes setsid wait for the command
     * and hand back its real exit code.
     */
    static List<String> execCommand(String containerRef, String pgidFile, String shellCommand) {
        return List.of(
                "docker", "exec", containerRef,
                "setsid", "-w", "sh", "-c",
                "echo $$ > " + pgidFile + "; exec sh -c \"$1\"",
                "_", shellCommand
        );
    }

    private ExecutionResult execInContainer(
            String containerRef,
            String shellCommand,
            Duration timeout,
            Consumer<String> onOutputChunk,
            CancelControl cancelControl
    ) throws IOException, InterruptedException {
        String execId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String pgidFile = "/tmp/.pgid-" + execId;
        List<String> cmd = execCommand(containerRef, pgidFile, shellCommand);

        AtomicBoolean killAttempted = new AtomicBoolean(false);
        Runnable killGroup = () -> {
            if (!killAttempted.compareAndSet(false, true)) {
                return;
            }
            killProcessGroup(containerRef, pgidFile);
        };
        cancelControl.onCancel(killGroup);

        return executor.execute(cmd, timeout, onOutputChunk, killGroup, cancelControl::isCancelled);
    }

    private void killProcessGroup(String containerRef, String pgidFile) {
        String script = "pgid=$(cat " + pgidFile + " 2>/dev/null); "
                + "if [ -n \"$pgid\" ]; then "
                + "kill -TERM -\"$pgid\" 2>/dev/null || true; "
                + "sleep 0.2; "
                + "kill -KILL -\"$pgid\" 2>/dev/null || true; "
                + "fi; rm -f " + pgidFile;
        try {
            executor.executeSimple(
                    List.of("docker", "exec", containerRef, "sh", "-c", script),
                    KILL_TIMEOUT
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        }
    }

    private String ensureContainer(String runId, Path workspace, String previousRef)
            throws IOException, InterruptedException {
        if (previousRef != null && !previousRef.isBlank()) {
            String adopted = adopt(previousRef);
            if (adopted != null) {
                return adopted;
            }
        }

        String byName = adopt(spec.containerName(runId));
        if (byName != null) {
            return byName;
        }

        ExecutionResult created = executor.executeSimple(createCommand(runId, workspace), SETUP_TIMEOUT);
        if (created.timedOut() || created.exitCode() != 0) {
            throw new IOException("Failed to start sandbox container: " + created.output());
        }
        String newContainerId = created.output() != null ? created.output().trim() : "";
        if (newContainerId.isBlank()) {
            throw new IOException("Docker returned an empty container id");
        }
        return newContainerId;
    }

    private String adopt(String containerRef) throws IOException, InterruptedException {
        ExecutionResult inspect = executor.executeSimple(
                List.of("docker", "inspect", "-f", "{{.State.Running}}", containerRef),
                SETUP_TIMEOUT
        );
        if (inspect.timedOut() || inspect.exitCode() != 0) {
            return null;
        }

        String running = inspect.output() != null ? inspect.output().trim() : "";
        if ("true".equalsIgnoreCase(running)) {
            return containerRef;
        }

        ExecutionResult started = executor.executeSimple(List.of("docker", "start", containerRef), SETUP_TIMEOUT);
        if (started.exitCode() == 0 && !started.timedOut()) {
            return containerRef;
        }
        throw new IOException("Failed to wake stopped container " + containerRef + ": " + started.output());
    }

    private List<String> createCommand(String runId, Path workspace) {
        List<String> command = new ArrayList<>(List.of(
                "docker", "run", "-d",
                "--name", spec.containerName(runId),
                "--label", APP_LABEL,
                "--label", "run_id=" + runId,
                "--init",
                "--memory", spec.memory(),
                "--memory-swap", spec.memory(),
                "--cpus", spec.cpus(),
                "--pids-limit", String.valueOf(spec.pidsLimit()),
                "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges"
        ));
        // Read-only root with a tmpfs per writable path, the seccomp profile and the AppArmor profile.
        command.addAll(hardening.dockerFlags());
        command.addAll(List.of(
                "--network", spec.network(),
                "--mount", "type=bind,source=" + workspace + ",target=" + SandboxSpec.WORKSPACE_MOUNT,
                "--workdir", SandboxSpec.WORKSPACE_MOUNT,
                spec.image(),
                "sleep", "infinity"
        ));
        return List.copyOf(command);
    }

    SandboxHardening hardening() {
        return hardening;
    }

    boolean removeContainer(String containerRef) {
        if (containerRef == null || containerRef.isBlank()) {
            return false;
        }
        try {
            ExecutionResult removed = executor.executeSimple(
                    List.of("docker", "rm", "-f", containerRef),
                    REAP_TIMEOUT
            );
            if (removed.timedOut() || removed.exitCode() != 0) {
                System.err.println("Could not remove sandbox container " + containerRef + ": "
                        + oneLine(removed.output()));
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            System.err.println("Could not remove sandbox container " + containerRef + ": " + e.getMessage());
            return false;
        }
    }

    private static boolean isContainerUnavailable(ExecutionResult result) {
        if (result.exitCode() == 0 || result.output() == null) {
            return false;
        }
        String lower = result.output().toLowerCase(Locale.ROOT);
        return lower.contains("no such container")
                || lower.contains("no such object")
                || (lower.contains("container") && lower.contains("is not running"))
                || (lower.contains("error response from daemon") && lower.contains("not running"));
    }

    private static String oneLine(String output) {
        return output == null ? "" : output.trim().replaceAll("\\s+", " ");
    }

    /** A {@link SandboxImage.Docker} that runs the real docker binary. */
    public static SandboxImage.Docker dockerBinary() {
        return (command, timeout) -> runProcess(command, timeout, chunk -> {}, () -> {}, () -> false);
    }

    static ExecutionResult runProcess(
            List<String> command,
            Duration timeout,
            Consumer<String> onOutputChunk,
            Runnable onKill,
            BooleanSupplier isCancelled
    ) throws IOException, InterruptedException {
        return SandboxProcess.run(command, timeout, onOutputChunk, onKill, isCancelled);
    }

}
