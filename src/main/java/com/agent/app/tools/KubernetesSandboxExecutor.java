package com.agent.app.tools;

import com.agent.app.telemetry.Telemetry;
import io.opentelemetry.api.trace.Span;

import com.agent.app.config.Config;
import com.agent.app.metrics.HarnessMetrics;
import com.agent.app.workspace.WorkspaceManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Kubernetes-backed {@link SandboxExecutor}: one pod per run instead of one container per run.
 *
 * <p>The shape is deliberately the same as {@link DockerSandboxExecutor}, because the contract is:
 * a disposable compute cache mounted onto the run's durable workspace, adopted by a deterministic
 * name after a restart, reused while it is warm, reaped when idle, and swept at startup for runs that
 * no longer exist. What changes is the client: pods are created from a manifest and commands run with
 * {@code kubectl exec}, so the harness pod needs no Docker socket and no privileged sidecar, and a
 * sandbox can be scheduled by the cluster rather than by the daemon it happens to live in.
 *
 * <p>The workspace is a {@code PersistentVolumeClaim} mounted at {@link SandboxSpec#WORKSPACE_MOUNT},
 * with the run's directory selected by {@code subPath}. The harness mounts the same claim at
 * {@code SANDBOX_PVC_MOUNT} (default {@code /data}), so a path under it in the harness is the same
 * path in the pod. A ReadWriteOnce claim is only mountable from one node, so when the harness pod
 * knows its node ({@code SANDBOX_NODE_NAME}, set from the downward API) the sandbox is pinned to that
 * node: the sandbox always lands where its workspace already is.
 */
public final class KubernetesSandboxExecutor implements SandboxExecutor {

    /** Marks a pod as ours, so the startup sweep never touches anyone else's pod. */
    static final String APP_LABEL = "app=theharness";
    /** The run a pod belongs to, so a sweep can tell a live pod from a leftover one. */
    static final String RUN_LABEL = "run-id";

    private static final Duration SETUP_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration REAP_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration KILL_TIMEOUT = Duration.ofSeconds(10);
    private static final Pattern POD_SAFE = Pattern.compile("[^a-z0-9-]");
    private static final Pattern LABEL_SAFE = Pattern.compile("[^A-Za-z0-9_.-]");

    /**
     * The writable paths inside a read-only root, and how much each may hold. They are emptyDir volumes,
     * so they cost the node's disk and not the run's workspace, and they are gone with the pod.
     */
    private static final List<String> WRITABLE_PATHS = List.of("/tmp", "/run", "/var/tmp");
    private static final List<String> WRITABLE_LIMITS = List.of("256Mi", "16Mi", "64Mi");

    @FunctionalInterface
    interface Kubectl {
        ExecutionResult run(
                List<String> command,
                Duration timeout,
                Consumer<String> onOutputChunk,
                Runnable onKill,
                BooleanSupplier isCancelled
        ) throws IOException, InterruptedException;

        default ExecutionResult runSimple(List<String> command, Duration timeout)
                throws IOException, InterruptedException {
            return run(command, timeout, chunk -> {}, () -> {}, () -> false);
        }
    }

    /**
     * Everything the executor needs that is not the sandbox spec itself: where the pods go, which
     * claim they mount, and which kubectl runs them.
     */
    public record Options(
            String namespace,
            String serviceAccount,
            String pvcName,
            Path pvcMount,
            String nodeName,
            String kubectl,
            int uid,
            Duration readyTimeout,
            int maxPods,
            Duration permitWait
    ) {
        public Options {
            namespace = requireToken(namespace, "namespace");
            serviceAccount = serviceAccount == null ? "" : serviceAccount.trim();
            pvcName = requireToken(pvcName, "SANDBOX_PVC");
            pvcMount = Objects.requireNonNull(pvcMount, "pvcMount must not be null").toAbsolutePath().normalize();
            nodeName = nodeName == null || nodeName.isBlank() ? null : nodeName.trim();
            kubectl = requireToken(kubectl, "kubectl");
            readyTimeout = Objects.requireNonNull(readyTimeout, "readyTimeout must not be null");
            permitWait = Objects.requireNonNull(permitWait, "permitWait must not be null");
            if (maxPods < 1) {
                throw new IllegalArgumentException("maxPods must be at least 1");
            }
        }

        public static Options fromConfig() {
            return new Options(
                    Config.getSandboxNamespace(),
                    Config.getSandboxServiceAccount(),
                    Config.getSandboxPvcName(),
                    Config.getSandboxPvcMount(),
                    Config.getSandboxNodeName(),
                    Config.getSandboxKubectl(),
                    Config.getSandboxUid(),
                    Config.getSandboxWait(),
                    Config.getMaxSandboxContainers(),
                    Config.getSandboxPermitWait()
            );
        }

        private static String requireToken(String value, String field) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(field + " must not be blank");
            }
            return value.trim();
        }
    }

    private static final class PodSlot {
        final ReentrantLock lock = new ReentrantLock();
        String podName;
        boolean ready;
        long lastUsedAt;
        int inFlight;
        /** True while this slot counts against the live-pod limit. */
        boolean holdsPermit;
    }

    private final SandboxSpec spec;
    private final Options options;
    private final Kubectl kubectl;
    private final Duration idleTtl;
    private final Clock clock;
    private final SandboxHardening hardening;
    private final ConcurrentHashMap<String, PodSlot> slots = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaperScheduler;
    private final Semaphore podPermits;
    /**
     * Collects the pod's startup phases off the run's own thread. The collection is two extra kubectl
     * calls, and doing them inline would push the very startup window they measure.
     */
    private final java.util.concurrent.ExecutorService phaseCollector;

    public KubernetesSandboxExecutor() {
        this(
                SandboxSpec.fromConfig(),
                Options.fromConfig(),
                KubernetesSandboxExecutor::runKubectl,
                Config.getSandboxIdleTtl(),
                Clock.systemUTC(),
                true
        );
    }

    public KubernetesSandboxExecutor(SandboxSpec spec, Options options, Duration idleTtl) {
        this(spec, options, KubernetesSandboxExecutor::runKubectl, idleTtl, Clock.systemUTC(), true);
    }

    KubernetesSandboxExecutor(
            SandboxSpec spec,
            Options options,
            Kubectl kubectl,
            Duration idleTtl,
            Clock clock,
            boolean startBackgroundReaper
    ) {
        this(spec, options, kubectl, idleTtl, clock, startBackgroundReaper, SandboxHardening.fromConfig());
    }

    KubernetesSandboxExecutor(
            SandboxSpec spec,
            Options options,
            Kubectl kubectl,
            Duration idleTtl,
            Clock clock,
            boolean startBackgroundReaper,
            SandboxHardening hardening
    ) {
        this.hardening = Objects.requireNonNull(hardening, "hardening must not be null");
        this.spec = Objects.requireNonNull(spec, "spec must not be null");
        this.options = Objects.requireNonNull(options, "options must not be null");
        this.kubectl = Objects.requireNonNull(kubectl, "kubectl must not be null");
        this.idleTtl = Objects.requireNonNull(idleTtl, "idleTtl must not be null");
        if (idleTtl.isNegative() || idleTtl.isZero()) {
            throw new IllegalArgumentException("idleTtl must be positive");
        }
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.podPermits = new Semaphore(options.maxPods(), true);
        this.phaseCollector = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "sandbox-startup-phases");
            t.setDaemon(true);
            return t;
        });

        if (startBackgroundReaper) {
            long intervalMs = Math.max(1_000L, Math.min(10_000L, idleTtl.toMillis() / 2));
            this.reaperScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sandbox-pod-idle-reaper");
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

    public Options options() {
        return options;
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
        String runId = WorkspaceManager.validateRunId(request.runId());

        if (cancel.isCancelled()) {
            return new ExecutionResult(-1, "", false, true);
        }

        PodSlot slot = slots.compute(runId, (k, existing) -> {
            PodSlot s = existing != null ? existing : new PodSlot();
            s.inFlight++;
            return s;
        });

        try {
            slot.lock.lock();
            try {
                if (slot.ready && slot.podName != null) {
                    readySink.accept(slot.podName);
                    ExecutionResult direct = execInPod(slot.podName, command, timeout, chunkSink, cancel);
                    if (direct.timedOut() || direct.cancelled() || !isPodUnavailable(direct)) {
                        return direct;
                    }
                    // The pod went away under us: drop it and start a fresh one below.
                    slot.ready = false;
                    slot.podName = null;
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
                                "Error: no sandbox slot free after " + options.permitWait().toSeconds() + "s, "
                                        + options.maxPods() + " sandbox pods are live (MAX_SANDBOX_CONTAINERS). "
                                        + "Try again shortly.",
                                false);
                    }
                    slot.holdsPermit = true;
                }

                String podName;
                long createRequestedAt = clock.millis();
                long podStart = System.nanoTime();
                // A pod is ready in about 1.6 s warm and 20 s or more at a hundred concurrent runs.
                // That gap is the point of this span.
                Span sandboxSpan = Telemetry.start("sandbox.start", Span.current());
                sandboxSpan.setAttribute(Telemetry.SANDBOX_BACKEND, "kubernetes");
                sandboxSpan.setAttribute(Telemetry.SANDBOX_COLD_START, true);
                sandboxSpan.setAttribute(Telemetry.RUN_ID, runId);
                PodReady pod;
                try {
                    pod = ensurePod(runId, workspace, createRequestedAt);
                } catch (IOException | InterruptedException | RuntimeException e) {
                    releasePermit(slot);
                    Telemetry.markError(sandboxSpan, e);
                    throw e;
                } finally {
                    HarnessMetrics.sandboxStartup(Duration.ofNanos(System.nanoTime() - podStart));
                    sandboxSpan.end();
                }
                podName = pod.name();
                slot.podName = podName;
                slot.ready = true;
                readySink.accept(podName);
                collectPhasesAsync(pod, request.onSandboxPhases());
                return execInPod(podName, command, timeout, chunkSink, cancel);
            } finally {
                slot.lock.unlock();
            }
        } finally {
            slots.computeIfPresent(runId, (k, s) -> {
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
        PodSlot removed = slots.remove(runId);
        String podName = removed != null && removed.podName != null
                ? removed.podName
                : podNameFor(WorkspaceManager.validateRunId(runId));
        deletePod(podName);
        if (removed != null) {
            releasePermit(removed);
        }
    }

    /** Pods this executor is holding a slot for right now. */
    public int livePods() {
        return options.maxPods() - podPermits.availablePermits();
    }

    public int maxPods() {
        return options.maxPods();
    }

    private boolean acquirePermit(CancelControl cancel) throws InterruptedException {
        long deadline = System.nanoTime() + options.permitWait().toNanos();
        while (true) {
            if (cancel.isCancelled()) {
                return false;
            }
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return podPermits.tryAcquire();
            }
            if (podPermits.tryAcquire(Math.min(left, TimeUnit.MILLISECONDS.toNanos(250)), TimeUnit.NANOSECONDS)) {
                return true;
            }
        }
    }

    private void releasePermit(PodSlot slot) {
        synchronized (slot) {
            if (slot.holdsPermit) {
                slot.holdsPermit = false;
                podPermits.release();
            }
        }
    }

    public int evictIdle() {
        long now = clock.millis();
        long ttlMs = idleTtl.toMillis();
        List<String> podsToDelete = new ArrayList<>();
        List<PodSlot> evictedSlots = new ArrayList<>();

        for (String runId : List.copyOf(slots.keySet())) {
            slots.computeIfPresent(runId, (k, slot) -> {
                if (slot.inFlight == 0 && (now - slot.lastUsedAt) >= ttlMs) {
                    if (slot.podName != null) {
                        podsToDelete.add(slot.podName);
                    }
                    evictedSlots.add(slot);
                    return null;
                }
                return slot;
            });
        }

        int evicted = 0;
        for (String podName : podsToDelete) {
            if (deletePod(podName)) {
                evicted++;
            }
        }
        evictedSlots.forEach(this::releasePermit);
        return evicted;
    }

    int cachedPodCount() {
        return slots.size();
    }

    @Override
    public int sweepOrphans(Set<String> liveRunIds) {
        Set<String> live = liveRunIds == null ? Set.of() : liveRunIds;
        List<String> orphanPods = new ArrayList<>();

        try {
            ExecutionResult listed = kubectl.runSimple(
                    List.of(
                            options.kubectl(), "-n", options.namespace(), "get", "pods",
                            "-l", APP_LABEL,
                            "-o", "jsonpath={range .items[*]}{.metadata.name}{\"\\t\"}"
                                    + "{.metadata.labels." + RUN_LABEL + "}{\"\\n\"}{end}"
                    ),
                    REAP_TIMEOUT
            );
            if (listed.timedOut() || listed.exitCode() != 0) {
                System.err.println("Could not list sandbox pods: " + oneLine(listed.output()));
                return 0;
            }
            String output = listed.output() != null ? listed.output() : "";
            for (String line : output.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int tab = trimmed.indexOf('\t');
                String podName = tab < 0 ? trimmed : trimmed.substring(0, tab);
                String runId = tab < 0 ? "" : trimmed.substring(tab + 1).trim();
                if (!live.contains(runId)) {
                    orphanPods.add(podName);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception e) {
            System.err.println("Could not list sandbox pods: " + e.getMessage());
            return 0;
        }

        int removed = 0;
        for (String podName : orphanPods) {
            if (deletePod(podName)) {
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
            System.err.println("Sandbox pod reaper failed: " + e.getMessage());
        }
    }

    /**
     * The pod for this run, adopted if a previous harness already made one, created and waited for
     * otherwise.
     */
    /**
     * What {@link #ensurePod} learned: the pod's name and the three moments on this side of the wire -
     * the harness asked for the pod, the API server had it, and the wait for Ready returned. They are
     * what says how much of a startup is the harness talking to the API server rather than the cluster.
     */
    record PodReady(String name, long requestedAt, long appliedAt, long waitReturnedAt) {}

    private PodReady ensurePod(String runId, Path workspace, long requestedAt) throws IOException, InterruptedException {
        String podName = podNameFor(runId);
        String subPath = workspaceSubPath(workspace);

        // One process, not two: a create that comes back AlreadyExists is the adoption path, because
        // the pod's name is derived from the run id. The old shape spent a `get` on every run just to
        // find out that the pod did not exist yet, which at four hundred concurrent runs is four
        // hundred extra processes and round trips on the API server for no information.
        Path manifest = Files.createTempFile("sandbox-pod-", ".yaml");
        long appliedAt;
        boolean adopted;
        try {
            Files.writeString(manifest, podManifest(podName, runId, subPath), StandardCharsets.UTF_8);
            ExecutionResult created = kubectl.runSimple(
                    List.of(options.kubectl(), "-n", options.namespace(), "create", "-f", manifest.toString()),
                    SETUP_TIMEOUT
            );
            appliedAt = clock.millis();
            if (created.timedOut()) {
                throw new IOException("Timed out creating sandbox pod " + podName);
            }
            String detail = created.output() == null ? "" : created.output();
            adopted = created.exitCode() != 0 && detail.contains("AlreadyExists");
            if (created.exitCode() != 0 && !adopted) {
                throw new IOException("Failed to create sandbox pod: " + oneLine(detail));
            }
        } finally {
            Files.deleteIfExists(manifest);
        }

        if (adopted) {
            // The pod already existed: this is a warm slot or a pod a previous harness left behind.
            // One read says which. A pod that can run is adopted as it is; a dead one is replaced,
            // which is the same thing the old pre-check did, just only when there is something to
            // check instead of on every run.
            ExecutionResult phase = kubectl.runSimple(
                    List.of(options.kubectl(), "-n", options.namespace(), "get", "pod", podName,
                            "-o", "jsonpath={.status.phase}"),
                    SETUP_TIMEOUT
            );
            String status = phase.output() == null ? "" : phase.output().trim();
            if ("Running".equalsIgnoreCase(status)) {
                return new PodReady(podName, requestedAt, appliedAt, clock.millis());
            }
            if (!"Pending".equalsIgnoreCase(status)) {
                deletePod(podName);
                return ensurePod(runId, workspace, requestedAt);
            }
        }

        ExecutionResult ready = kubectl.runSimple(
                List.of(options.kubectl(), "-n", options.namespace(), "wait",
                        "--for=condition=Ready", "--timeout=" + options.readyTimeout().toSeconds() + "s",
                        "pod/" + podName),
                options.readyTimeout().plusSeconds(15)
        );
        long waitReturnedAt = clock.millis();
        if (ready.timedOut() || ready.exitCode() != 0) {
            String detail = oneLine(ready.output());
            ExecutionResult describe = kubectl.runSimple(
                    List.of(options.kubectl(), "-n", options.namespace(), "get", "pod", podName,
                            "-o", "jsonpath={.status.conditions[*].message}"),
                    REAP_TIMEOUT
            );
            // An adopted pod that never came ready is a leftover, not this run's work: replace it so
            // the next attempt starts clean.
            deletePod(podName);
            throw new IOException("Sandbox pod " + podName + " did not become ready"
                    + (adopted ? " (adopted an existing pod)" : "")
                    + (detail.isEmpty() ? "" : ": " + detail)
                    + (describe.output() == null || describe.output().isBlank() ? "" : " (" + oneLine(describe.output()) + ")"));
        }
        return new PodReady(podName, requestedAt, appliedAt, waitReturnedAt);
    }

    /**
     * The AppArmor annotation's value. A bare profile name means a profile loaded on the node, which
     * Kubernetes spells {@code localhost/<name>}; the two built-in values are passed through.
     */
    static String appArmorValue(String profile) {
        String trimmed = profile == null ? "" : profile.trim();
        if (trimmed.equals("unconfined") || trimmed.equals("runtime/default") || trimmed.startsWith("localhost/")) {
            return trimmed;
        }
        return "localhost/" + trimmed;
    }

    /**
     * The pod manifest. It is a string rather than a client library so the harness keeps its one
     * dependency-free path to the cluster: whatever {@code kubectl} the image carries is the API this
     * code speaks.
     */
    String podManifest(String podName, String runId, String subPath) {
        StringBuilder yaml = new StringBuilder(1024);
        yaml.append("apiVersion: v1\n")
                .append("kind: Pod\n")
                .append("metadata:\n")
                .append("  name: ").append(podName).append('\n')
                .append("  namespace: ").append(options.namespace()).append('\n');
        if (hardening.appArmorProfile() != null) {
            // The runtime's own profile when none is named, a named profile loaded on the node when one
            // is. The annotation is still the only way to set it for a pod on the Kubernetes versions
            // this chart supports, and an unknown profile name makes the pod fail to start rather than
            // run unconfined.
            yaml.append("  annotations:\n")
                    .append("    container.apparmor.security.beta.kubernetes.io/sandbox: ")
                    .append(appArmorValue(hardening.appArmorProfile())).append('\n');
        }
        yaml.append("  labels:\n")
                .append("    app: theharness\n")
                .append("    ").append(RUN_LABEL).append(": \"").append(labelValueFor(runId)).append("\"\n")
                .append("spec:\n")
                .append("  restartPolicy: Never\n")
                .append("  terminationGracePeriodSeconds: 0\n")
                // A sandbox runs model-written commands; it must never hold a token for the cluster.
                .append("  automountServiceAccountToken: false\n")
                .append("  enableServiceLinks: false\n");
        if (options.serviceAccount() != null && !options.serviceAccount().isBlank()) {
            yaml.append("  serviceAccountName: ").append(options.serviceAccount()).append('\n');
        }
        if (options.nodeName() != null) {
            // ReadWriteOnce claim: the pod has to land on the node that already has the volume.
            yaml.append("  nodeName: ").append(options.nodeName()).append('\n');
        }
        yaml.append("  securityContext:\n")
                .append("    runAsUser: ").append(options.uid()).append('\n')
                .append("    runAsGroup: ").append(options.uid()).append('\n')
                .append("    runAsNonRoot: true\n")
                .append("    seccompProfile:\n")
                .append("      type: RuntimeDefault\n")
                .append("  containers:\n")
                .append("    - name: sandbox\n")
                .append("      image: ").append(spec.image()).append('\n')
                .append("      imagePullPolicy: IfNotPresent\n")
                .append("      command: [\"sleep\", \"infinity\"]\n")
                .append("      workingDir: ").append(SandboxSpec.WORKSPACE_MOUNT).append('\n')
                .append("      securityContext:\n")
                .append("        allowPrivilegeEscalation: false\n")
                .append("        privileged: false\n")
                .append("        capabilities:\n")
                .append("          drop: [\"ALL\"]\n");
        if (hardening.readOnlyRoot()) {
            yaml.append("        readOnlyRootFilesystem: true\n");
        }
        yaml.append("      resources:\n")
                .append("        requests:\n")
                // What the scheduler reserves is not what the sandbox may use: a request equal to the
                // limit reserves the whole cluster at four hundred concurrent runs, and the pods queue
                // for capacity instead of starting. The limit stays where it was.
                .append("          cpu: \"").append(cpuQuantity(requestedCpu())).append("\"\n")
                .append("          memory: \"").append(memoryQuantity(spec.memory())).append("\"\n")
                .append("        limits:\n")
                .append("          cpu: \"").append(cpuQuantity(spec.cpus())).append("\"\n")
                .append("          memory: \"").append(memoryQuantity(spec.memory())).append("\"\n")
                .append("      volumeMounts:\n")
                .append("        - name: workspace\n")
                .append("          mountPath: ").append(SandboxSpec.WORKSPACE_MOUNT).append('\n')
                .append("          subPath: ").append(subPath).append('\n');
        if (hardening.readOnlyRoot()) {
            for (int i = 0; i < WRITABLE_PATHS.size(); i++) {
                yaml.append("        - name: writable-").append(i).append('\n')
                        .append("          mountPath: ").append(WRITABLE_PATHS.get(i)).append('\n');
            }
            yaml.append("        - name: writable-home\n")
                    .append("          mountPath: /home/agent\n");
        }
        yaml.append("  volumes:\n")
                .append("    - name: workspace\n")
                .append("      persistentVolumeClaim:\n")
                .append("        claimName: ").append(options.pvcName()).append('\n');
        if (hardening.readOnlyRoot()) {
            for (int i = 0; i < WRITABLE_PATHS.size(); i++) {
                yaml.append("    - name: writable-").append(i).append('\n')
                        .append("      emptyDir:\n")
                        .append("        sizeLimit: ").append(WRITABLE_LIMITS.get(i)).append('\n');
            }
            yaml.append("    - name: writable-home\n")
                    .append("      emptyDir:\n")
                    .append("        sizeLimit: 256Mi\n");
        }
        return yaml.toString();
    }

    /** The run's directory inside the claim, as a {@code subPath}. */
    String workspaceSubPath(Path workspace) {
        Path absolute = workspace.toAbsolutePath().normalize();
        if (!absolute.startsWith(options.pvcMount())) {
            throw new IllegalArgumentException("Workspace " + absolute + " is not under SANDBOX_PVC_MOUNT "
                    + options.pvcMount() + ", so no sandbox pod can mount it");
        }
        return options.pvcMount().relativize(absolute).toString().replace('\\', '/');
    }

    /** Deterministic, DNS-1123 safe pod name, so a restarted harness adopts the same pod. */
    static String podNameFor(String runId) {
        String valid = WorkspaceManager.validateRunId(runId).toLowerCase(Locale.ROOT);
        String sanitized = POD_SAFE.matcher(valid).replaceAll("-");
        String suffix = Integer.toHexString(valid.hashCode());
        int keep = Math.max(1, 63 - "theharness-".length() - 1 - suffix.length());
        String head = sanitized.length() > keep ? sanitized.substring(0, keep) : sanitized;
        return ("theharness-" + head + "-" + suffix).replaceAll("-+$", "");
    }

    static String labelValueFor(String runId) {
        String valid = WorkspaceManager.validateRunId(runId);
        String sanitized = LABEL_SAFE.matcher(valid).replaceAll("-");
        return sanitized.length() > 63 ? sanitized.substring(0, 63) : sanitized;
    }

    /** {@code 1g}/{@code 512m} to the Kubernetes quantity it means. */
    static String memoryQuantity(String memory) {
        String value = memory == null ? "" : memory.trim();
        if (value.isEmpty()) {
            return "1Gi";
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.endsWith("gi")) {
            return value.substring(0, value.length() - 2) + "Gi";
        }
        if (lower.endsWith("mi")) {
            return value.substring(0, value.length() - 2) + "Mi";
        }
        if (lower.endsWith("ki")) {
            return value.substring(0, value.length() - 2) + "Ki";
        }
        if (lower.endsWith("g")) {
            return value.substring(0, value.length() - 1) + "Gi";
        }
        if (lower.endsWith("m")) {
            return value.substring(0, value.length() - 1) + "Mi";
        }
        if (lower.endsWith("k")) {
            return value.substring(0, value.length() - 1) + "Ki";
        }
        return value + "Gi";
    }

    /** {@code 1.0}/{@code 0.5} to the Kubernetes quantity it means. */
    static String cpuQuantity(String cpus) {
        String value = cpus == null ? "" : cpus.trim();
        if (value.isEmpty()) {
            return "1";
        }
        if (value.endsWith("m")) {
            return value;
        }
        try {
            double cores = Double.parseDouble(value);
            if (cores >= 1.0 && cores == Math.rint(cores)) {
                return String.valueOf((long) cores);
            }
            return Math.round(cores * 1000) + "m";
        } catch (NumberFormatException notANumber) {
            return value;
        }
    }

    /**
     * Reads the pod's own account of its startup - the timestamps on its conditions, its container
     * status, and the events the scheduler and kubelet wrote for it - and hands the caller one JSON
     * object of epoch milliseconds. It runs off the run's thread because it is two extra kubectl calls
     * and the window it measures is the one the run is waiting on.
     */
    private void collectPhasesAsync(PodReady pod, Consumer<String> sink) {
        if (phaseCollector == null) {
            return;
        }
        phaseCollector.execute(() -> {
            try {
                sink.accept(podPhases(pod));
            } catch (Exception e) {
                System.err.println("Could not read sandbox startup phases for " + pod.name() + ": " + e.getMessage());
            }
        });
    }

    /**
     * The startup phases of one pod, as epoch millis, from the cluster's own record of it.
     *
     * <p>Two clocks appear here on purpose. {@code requested_ms}, {@code applied_ms} and
     * {@code wait_returned_ms} are this harness's own clock, taken around the {@code kubectl apply}
     * and the wait for Ready: the difference between the first two is what the harness spends making
     * the API call, before the cluster has done anything. Everything else is the API server's clock,
     * read from the pod and from the events the scheduler and the kubelet wrote for it. Events carry
     * {@code eventTime}, which is a microsecond timestamp; the older {@code lastTimestamp} and the
     * condition {@code lastTransitionTime} are whole seconds, so they are only the fallback.
     *
     * <p>A phase the cluster did not report is -1 rather than zero, so a missing event can never read
     * as a free phase.
     */
    String podPhases(PodReady pod) throws IOException, InterruptedException {
        ExecutionResult podJson = kubectl.runSimple(
                List.of(options.kubectl(), "-n", options.namespace(), "get", "pod", pod.name(), "-o", "json"),
                REAP_TIMEOUT
        );
        ExecutionResult eventJson = kubectl.runSimple(
                List.of(options.kubectl(), "-n", options.namespace(), "get", "events",
                        "--field-selector", "involvedObject.name=" + pod.name(), "-o", "json"),
                REAP_TIMEOUT
        );

        long created = -1L;
        long scheduled = -1L;
        long ready = -1L;
        long started = -1L;
        try {
            com.fasterxml.jackson.databind.JsonNode root = MAPPER.readTree(text(podJson));
            com.fasterxml.jackson.databind.JsonNode meta = root.path("metadata");
            created = epochMillis(meta.path("creationTimestamp").asText(null));
            for (com.fasterxml.jackson.databind.JsonNode condition : root.path("status").path("conditions")) {
                String type = condition.path("type").asText("");
                if ("PodScheduled".equals(type)) {
                    scheduled = epochMillis(condition.path("lastTransitionTime").asText(null));
                } else if ("Ready".equals(type)) {
                    ready = epochMillis(condition.path("lastTransitionTime").asText(null));
                }
            }
            for (com.fasterxml.jackson.databind.JsonNode status : root.path("status").path("containerStatuses")) {
                long at = epochMillis(status.path("state").path("running").path("startedAt").asText(null));
                if (at > 0L) {
                    started = at;
                }
            }
        } catch (RuntimeException | IOException unreadablePod) {
            // Left at -1: a pod that cannot be read is a phase that was not measured, not a zero.
        }

        java.util.Map<String, Long> events = new java.util.LinkedHashMap<>();
        StringBuilder eventLog = new StringBuilder(128);
        try {
            com.fasterxml.jackson.databind.JsonNode root = MAPPER.readTree(text(eventJson));
            for (com.fasterxml.jackson.databind.JsonNode item : root.path("items")) {
                String reason = item.path("reason").asText("");
                long at = firstPositive(
                        epochMillis(item.path("eventTime").asText(null)),
                        epochMillis(item.path("lastTimestamp").asText(null)),
                        epochMillis(item.path("firstTimestamp").asText(null))
                );
                if (reason.isEmpty() || at <= 0L) {
                    continue;
                }
                events.putIfAbsent(reason, at);
                eventLog.append(reason).append('=').append(at).append(';');
            }
        } catch (RuntimeException | IOException unreadableEvents) {
            eventLog.append("unreadable");
        }

        StringBuilder json = new StringBuilder(512);
        json.append('{')
                .append("\"requested_ms\":").append(pod.requestedAt())
                .append(",\"applied_ms\":").append(pod.appliedAt())
                .append(",\"wait_returned_ms\":").append(pod.waitReturnedAt())
                .append(",\"created_ms\":").append(created)
                .append(",\"scheduled_ms\":").append(scheduled)
                .append(",\"pulling_ms\":").append(events.getOrDefault("Pulling", -1L))
                .append(",\"pulled_ms\":").append(events.getOrDefault("Pulled", -1L))
                .append(",\"containers_created_ms\":").append(events.getOrDefault("Created", -1L))
                .append(",\"started_ms\":").append(started > 0L ? started : events.getOrDefault("Started", -1L))
                .append(",\"ready_ms\":").append(ready)
                .append(",\"events\":\"").append(eventLog.toString().replace("\\", "/").replace("\"", "'"))
                .append("\"}");
        return json.toString();
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private static String text(ExecutionResult result) {
        return result.output() == null ? "" : result.output();
    }

    private static long firstPositive(long... values) {
        for (long value : values) {
            if (value > 0L) {
                return value;
            }
        }
        return -1L;
    }

    /** An RFC 3339 timestamp, with or without fractional seconds, as epoch millis; -1 when absent. */
    static long epochMillis(String timestamp) {
        String value = timestamp == null ? "" : timestamp.trim();
        if (value.isEmpty() || "null".equals(value)) {
            return -1L;
        }
        try {
            return java.time.Instant.parse(value).toEpochMilli();
        } catch (RuntimeException notATimestamp) {
            return -1L;
        }
    }

    /** The CPU request for a sandbox pod: SANDBOX_CPU_REQUEST when set, otherwise SANDBOX_CPUS. */
    private String requestedCpu() {
        String configured = Config.getSandboxCpuRequest();
        return configured == null || configured.isBlank() ? spec.cpus() : configured.trim();
    }

    private ExecutionResult execInPod(
            String podName,
            String shellCommand,
            Duration timeout,
            Consumer<String> onOutputChunk,
            CancelControl cancelControl
    ) throws IOException, InterruptedException {
        String execId = Long.toHexString(System.nanoTime());
        String pgidFile = "/tmp/.pgid-" + execId;
        List<String> cmd = execCommand(options.kubectl(), options.namespace(), podName, pgidFile, shellCommand);

        AtomicBoolean killAttempted = new AtomicBoolean(false);
        Runnable killGroup = () -> {
            if (!killAttempted.compareAndSet(false, true)) {
                return;
            }
            killProcessGroup(podName, pgidFile);
        };
        cancelControl.onCancel(killGroup);

        return kubectl.run(cmd, timeout, onOutputChunk, killGroup, cancelControl::isCancelled);
    }

    /**
     * The same process-group trick the Docker backend uses, for the same reason: killing the client
     * must kill the command, and a timeout must take everything the command started with it.
     */
    static List<String> execCommand(String kubectl, String namespace, String podName, String pgidFile, String shellCommand) {
        return List.of(
                kubectl, "-n", namespace, "exec", podName, "--",
                "setsid", "-w", "sh", "-c",
                "echo $$ > " + pgidFile + "; exec sh -c \"$1\"",
                "_", shellCommand
        );
    }

    private void killProcessGroup(String podName, String pgidFile) {
        String script = "pgid=$(cat " + pgidFile + " 2>/dev/null); "
                + "if [ -n \"$pgid\" ]; then "
                + "kill -TERM -\"$pgid\" 2>/dev/null || true; "
                + "sleep 0.2; "
                + "kill -KILL -\"$pgid\" 2>/dev/null || true; "
                + "fi; rm -f " + pgidFile;
        try {
            kubectl.runSimple(
                    List.of(options.kubectl(), "-n", options.namespace(), "exec", podName, "--", "sh", "-c", script),
                    KILL_TIMEOUT
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        }
    }

    boolean deletePod(String podName) {
        if (podName == null || podName.isBlank()) {
            return false;
        }
        try {
            ExecutionResult removed = kubectl.runSimple(
                    List.of(options.kubectl(), "-n", options.namespace(), "delete", "pod", podName,
                            "--ignore-not-found", "--grace-period=0", "--force"),
                    REAP_TIMEOUT
            );
            if (removed.timedOut() || removed.exitCode() != 0) {
                System.err.println("Could not delete sandbox pod " + podName + ": " + oneLine(removed.output()));
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            System.err.println("Could not delete sandbox pod " + podName + ": " + e.getMessage());
            return false;
        }
    }

    private static boolean isPodUnavailable(ExecutionResult result) {
        if (result.exitCode() == 0 || result.output() == null) {
            return false;
        }
        String lower = result.output().toLowerCase(Locale.ROOT);
        return lower.contains("not found")
                || lower.contains("is not running")
                || lower.contains("unable to upgrade connection")
                || lower.contains("container not found")
                || lower.contains("error from server (notfound)");
    }

    private static String oneLine(String output) {
        if (output == null) {
            return "";
        }
        String flat = output.trim().replaceAll("\\s+", " ");
        return flat.length() > 400 ? flat.substring(0, 400) + "..." : flat;
    }

    static ExecutionResult runKubectl(
            List<String> command,
            Duration timeout,
            Consumer<String> onOutputChunk,
            Runnable onKill,
            BooleanSupplier isCancelled
    ) throws IOException, InterruptedException {
        return SandboxProcess.run(command, timeout, onOutputChunk, onKill, isCancelled);
    }
}
