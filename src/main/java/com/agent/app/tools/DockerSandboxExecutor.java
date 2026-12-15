package com.agent.app.tools;

import com.agent.app.config.Config;
import com.agent.app.workspace.WorkspaceManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Docker-backed {@link SandboxExecutor} that caches warm containers per run and reaps them after an
 * idle TTL while leaving the host workspace volume untouched.
 */
public final class DockerSandboxExecutor implements SandboxExecutor {

    /** Label that marks a container as ours, so the startup sweep never touches anyone else's. */
    static final String APP_LABEL = "app=theharness";

    private static final Duration SETUP_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration REAP_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_OUTPUT_BYTES = 16_384;

    @FunctionalInterface
    interface CommandExecutor {
        ExecutionResult execute(List<String> command, Duration timeout) throws IOException, InterruptedException;
    }

    private static final class ContainerSlot {
        final ReentrantLock lock = new ReentrantLock();
        String containerRef;
        long lastUsedAt;
        int inFlight;
    }

    private final SandboxSpec spec;
    private final CommandExecutor executor;
    private final Duration idleTtl;
    private final Clock clock;
    private final ConcurrentHashMap<String, ContainerSlot> slots = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaperScheduler;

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
            CommandExecutor executor,
            Duration idleTtl,
            Clock clock,
            boolean startBackgroundReaper
    ) {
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
    public ExecutionResult execute(String runId, Path workspace, String command, Duration timeout)
            throws IOException, InterruptedException {
        Objects.requireNonNull(workspace, "workspace must not be null");
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(timeout, "timeout must not be null");
        String validRunId = WorkspaceManager.validateRunId(runId);

        ContainerSlot slot = slots.compute(validRunId, (k, existing) -> {
            ContainerSlot s = existing != null ? existing : new ContainerSlot();
            s.inFlight++;
            return s;
        });

        try {
            slot.lock.lock();
            try {
                if (slot.containerRef != null && !slot.containerRef.isBlank()) {
                    ExecutionResult direct = execInContainer(slot.containerRef, command, timeout);
                    if (direct.timedOut() || !isContainerUnavailable(direct)) {
                        return direct;
                    }
                }

                String containerRef = ensureContainer(validRunId, workspace, slot.containerRef);
                slot.containerRef = containerRef;
                return execInContainer(containerRef, command, timeout);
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
    }

    public int evictIdle() {
        long now = clock.millis();
        long ttlMs = idleTtl.toMillis();
        List<String> refsToRemove = new ArrayList<>();

        for (String runId : List.copyOf(slots.keySet())) {
            slots.computeIfPresent(runId, (k, slot) -> {
                if (slot.inFlight == 0 && (now - slot.lastUsedAt) >= ttlMs) {
                    if (slot.containerRef != null && !slot.containerRef.isBlank()) {
                        refsToRemove.add(slot.containerRef);
                    }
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
            ExecutionResult listed = executor.execute(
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

    private ExecutionResult execInContainer(String containerRef, String shellCommand, Duration timeout)
            throws IOException, InterruptedException {
        return executor.execute(List.of("docker", "exec", containerRef, "sh", "-c", shellCommand), timeout);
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

        ExecutionResult created = executor.execute(createCommand(runId, workspace), SETUP_TIMEOUT);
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
        ExecutionResult inspect = executor.execute(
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

        ExecutionResult started = executor.execute(List.of("docker", "start", containerRef), SETUP_TIMEOUT);
        if (started.exitCode() == 0 && !started.timedOut()) {
            return containerRef;
        }
        throw new IOException("Failed to wake stopped container " + containerRef + ": " + started.output());
    }

    private List<String> createCommand(String runId, Path workspace) {
        return List.of(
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
                "--security-opt", "no-new-privileges",
                "--network", spec.network(),
                "--mount", "type=bind,source=" + workspace + ",target=" + SandboxSpec.WORKSPACE_MOUNT,
                "--workdir", SandboxSpec.WORKSPACE_MOUNT,
                spec.image(),
                "sleep", "infinity"
        );
    }

    boolean removeContainer(String containerRef) {
        if (containerRef == null || containerRef.isBlank()) {
            return false;
        }
        try {
            ExecutionResult removed = executor.execute(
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

    static ExecutionResult runProcess(List<String> command, Duration timeout)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();

        AtomicBoolean timedOut = new AtomicBoolean(false);
        Thread watchdog = Thread.ofVirtual().start(() -> {
            try {
                if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    timedOut.set(true);
                    process.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
            }
        });

        String output;
        try (InputStream in = process.getInputStream()) {
            output = readBounded(in, MAX_OUTPUT_BYTES);
        } finally {
            watchdog.interrupt();
        }

        int exitCode = process.waitFor();
        if (timedOut.get()) {
            return new ExecutionResult(-1, output, true);
        }
        return new ExecutionResult(exitCode, output, false);
    }

    private static String readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        boolean truncated = false;
        int read;
        while ((read = in.read(chunk)) != -1) {
            int remaining = maxBytes - buffer.size();
            if (remaining > 0) {
                int toWrite = Math.min(read, remaining);
                buffer.write(chunk, 0, toWrite);
                if (toWrite < read) {
                    truncated = true;
                }
            } else {
                truncated = true;
            }
        }
        String text = buffer.toString(StandardCharsets.UTF_8);
        return truncated ? text + "\n...[truncated]" : text;
    }
}
