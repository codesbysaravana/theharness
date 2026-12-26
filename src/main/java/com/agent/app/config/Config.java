package com.agent.app.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public class Config {

    private static final Map<String, String> DOT_ENV = loadDotEnv(Path.of(".env"));
    private static final String DEFAULT_AUTH_SERVICE_URL = "http://localhost:8081";
    private static final String DEFAULT_INSTANCE_ID = buildDefaultInstanceId();

    public static String getOpenAiApiKey() {
        String key = get("OPENAI_API_KEY");
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("OPENAI_API_KEY is not set");
        }
        return key;
    }

    public static String getJwtSecret() {
        String secret = get("JWT_SECRET");
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("JWT_SECRET is not set");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("JWT_SECRET must be at least 32 bytes");
        }
        return secret;
    }

    public static String getAuthServiceUrl() {
        String url = get("AUTH_SERVICE_URL");
        return (url != null && !url.isBlank()) ? url.replaceAll("/+$", "") : DEFAULT_AUTH_SERVICE_URL;
    }

    /**
     * The token {@code git_push} uses. Unset means the tool refuses every push: a run never gets to
     * reach a remote the harness holds no credential for.
     */
    public static String getGitPushToken() {
        String token = get("GIT_PUSH_TOKEN");
        return token == null || token.isBlank() ? null : token.trim();
    }

    /**
     * The remotes {@code git_push} may push to, comma separated. An entry is {@code host},
     * {@code host/owner}, {@code host/owner/repo}, or {@code *.host} for subdomains. Unset means no push
     * is allowed at all: a token on its own would let a run hand it to any host a cloned repository
     * names, which is one prompt injection away from a leak.
     */
    public static java.util.List<String> getGitPushAllowedRemotes() {
        String raw = get("GIT_PUSH_ALLOWED_REMOTES");
        java.util.List<String> allowed = new java.util.ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return java.util.List.of();
        }
        for (String piece : raw.split(",")) {
            String entry = piece.trim();
            if (!entry.isEmpty()) {
                allowed.add(entry);
            }
        }
        return java.util.List.copyOf(allowed);
    }

    /**
     * The reasoning effort a run asks for. Unset means the request says nothing about reasoning at all,
     * which is what a model that cannot reason needs; set it and the request also asks for a summary,
     * because that summary is what the API streams while the model is still thinking.
     */
    public static String getReasoningEffort() {
        String effort = get("REASONING_EFFORT");
        return effort == null || effort.isBlank() ? null : effort.trim();
    }

    /** The model every run calls. Anything the Responses API accepts works here. */
    public static String getModelName() {
        return getOrDefault("MODEL_NAME", "gpt-4o-mini");
    }

    /**
     * The uid the sandbox runs as. A repository cloned on the host belongs to whoever the harness runs
     * as, so the clone is handed to this uid; git inside the sandbox refuses a repository it does not own.
     */
    public static int getSandboxUid() {
        return getPositiveInt("SANDBOX_UID", 1000);
    }

    public static String getSandboxImage() {
        return getOrDefault("SANDBOX_IMAGE", "theharness-sandbox:latest");
    }

    /**
     * Where sandbox commands run: {@code docker} (one container per run through the daemon at
     * DOCKER_HOST) or {@code kubernetes} (one pod per run, created through kubectl in this pod's
     * namespace). The Kubernetes backend needs SANDBOX_PVC, SANDBOX_NAMESPACE and the RBAC in
     * deploy/helm/theharness to be able to create and exec into pods.
     */
    public static String getSandboxBackend() {
        return getOrDefault("SANDBOX_BACKEND", "docker").trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** The namespace sandbox pods are created in: the one the harness runs in, by default. */
    public static String getSandboxNamespace() {
        return getOrDefault("SANDBOX_NAMESPACE", "theharness");
    }

    /**
     * The service account a sandbox pod runs as. Empty means the namespace's default one; the pod
     * never gets a token either way, because a sandbox runs model-written commands.
     */
    public static String getSandboxServiceAccount() {
        String value = get("SANDBOX_SERVICE_ACCOUNT");
        return value == null ? "" : value.trim();
    }

    /** The claim holding the run workspaces, mounted in the harness and in every sandbox pod. */
    public static String getSandboxPvcName() {
        return getOrDefault("SANDBOX_PVC", "harness-data");
    }

    /** Where that claim is mounted in the harness pod, so a workspace path can become a subPath. */
    public static java.nio.file.Path getSandboxPvcMount() {
        String value = get("SANDBOX_PVC_MOUNT");
        return java.nio.file.Path.of(value == null || value.isBlank() ? "/data" : value.trim());
    }

    /**
     * The node this harness pod runs on, set from the downward API. A sandbox pod is pinned to it,
     * because a ReadWriteOnce claim is only mountable from the node that already has it.
     */
    public static String getSandboxNodeName() {
        String value = get("SANDBOX_NODE_NAME");
        return value == null || value.isBlank() ? null : value.trim();
    }

    public static String getSandboxKubectl() {
        return getOrDefault("SANDBOX_KUBECTL", "kubectl");
    }

    /** How long a sandbox pod may take to become Ready before the tool call fails. */
    public static java.time.Duration getSandboxWait() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("SANDBOX_POD_READY_SECONDS", get("SANDBOX_POD_READY_SECONDS"), 120L)
        );
    }

    /**
     * Where prebuilt sandbox image tarballs live. {@code sandbox/build.sh --save} writes them here, and
     * the harness loads one when the image is missing instead of building it again.
     */
    /**
     * The CPU a sandbox pod requests, separate from the CPU it may use. A request is what the
     * scheduler reserves; at four hundred concurrent runs a request equal to the limit reserves the
     * whole cluster and pods wait for capacity instead of starting. Empty means "same as SANDBOX_CPUS".
     */
    public static String getSandboxCpuRequest() {
        return get("SANDBOX_CPU_REQUEST");
    }

    public static java.nio.file.Path getSandboxImageStore() {
        String configured = get("SANDBOX_IMAGE_STORE");
        if (configured != null && !configured.isBlank()) {
            return java.nio.file.Path.of(configured.trim());
        }
        return java.nio.file.Path.of(System.getProperty("user.home"), ".cache", "theharness", "images");
    }

    /** The directory holding the sandbox Dockerfile, used only when neither the image nor a tarball exists. */
    public static java.nio.file.Path getSandboxBuildDir() {
        return java.nio.file.Path.of(getOrDefault("SANDBOX_BUILD_DIR", "sandbox"));
    }

    /** {@code false} skips the check at startup, for a box that puts the image there another way. */
    public static boolean isSandboxImageEnsureEnabled() {
        return !"false".equalsIgnoreCase(getOrDefault("SANDBOX_IMAGE_ENSURE", "true"));
    }

    /**
     * Where {@code git_clone} keeps one bare mirror per repository it has already fetched. A second run
     * that reads the same repository clones it from here instead of over the network.
     */
    public static java.nio.file.Path getCloneCacheDir() {
        String configured = get("CLONE_CACHE_DIR");
        if (configured != null && !configured.isBlank()) {
            return java.nio.file.Path.of(configured.trim());
        }
        return java.nio.file.Path.of(System.getProperty("user.home"), ".cache", "theharness", "repos");
    }

    /**
     * How long a mirror may serve clones before it asks the remote again. The default trades a few
     * minutes of staleness for not paying for the same repository twice inside one working session.
     */
    public static int getCloneCacheTtlSeconds() {
        return getPositiveInt("CLONE_CACHE_TTL_SECONDS", 300);
    }

    /**
     * How much disk the mirror cache may take before the least recently used mirror is dropped. Mirrors
     * differ by orders of magnitude, so the cache is bounded by bytes rather than by how many it holds.
     */
    public static long getCloneCacheMaxBytes() {
        return getPositiveLong("CLONE_CACHE_MAX_BYTES", 2L * 1024 * 1024 * 1024);
    }

    /** {@code false} clones every repository straight from the remote, as before the cache existed. */
    public static boolean isCloneCacheEnabled() {
        return !"false".equalsIgnoreCase(getOrDefault("CLONE_CACHE_ENABLED", "true"));
    }

    /**
     * {@code none} by default: a shell driven by a model does not get a network unless someone says so.
     * Set {@code SANDBOX_NETWORK=bridge} when a run has to install packages.
     */
    public static String getSandboxNetwork() {
        return getOrDefault("SANDBOX_NETWORK", "none");
    }

    /**
     * Hosts {@code fetch_url} and {@code git_clone} may read from, comma separated, with
     * {@code *.example.com} matching subdomains. Unset means the built-in public GitHub set; anything set
     * replaces that list entirely, so a deployment names exactly what a run may read.
     */
    public static java.util.List<String> getFetchAllowedHosts() {
        java.util.List<String> configured =
                com.agent.app.tools.HostFetchTools.parseHosts(get("FETCH_ALLOWED_HOSTS"));
        return configured.isEmpty()
                ? com.agent.app.tools.HostFetchTools.DEFAULT_HOSTS
                : java.util.List.copyOf(configured);
    }

    public static String getSandboxMemory() {
        return getOrDefault("SANDBOX_MEMORY", "1g");
    }

    public static String getSandboxCpus() {
        return getOrDefault("SANDBOX_CPUS", "1.0");
    }

    public static int getSandboxPidsLimit() {
        return getPositiveInt("SANDBOX_PIDS_LIMIT", 256);
    }

    /**
     * The seccomp profile every sandbox container is created with. Defaults to the profile shipped in
     * {@code sandbox/seccomp.json}, which is the one {@code sandbox/Dockerfile} lives beside.
     *
     * <p>{@code unconfined} turns it off and is the only way to run without one; a path that does not
     * exist is a startup failure rather than a quiet fallback, because a sandbox that silently loses
     * its profile is a sandbox that looks hardened and is not.
     */
    public static String getSandboxSeccompProfile() {
        String configured = get("SANDBOX_SECCOMP_PROFILE");
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        return getSandboxBuildDir().resolve("seccomp.json").toString();
    }

    /**
     * The AppArmor profile sandbox containers are created with. Empty means whatever the container
     * runtime applies by default ({@code docker-default} on Docker), which is still a profile; naming
     * one here needs that profile loaded on every host. {@code unconfined} asks for none.
     */
    public static String getSandboxAppArmorProfile() {
        String configured = get("SANDBOX_APPARMOR_PROFILE");
        return configured == null ? "" : configured.trim();
    }

    /**
     * Whether the sandbox container's root filesystem is read-only, with the workspace and the tmp
     * mounts left writable. {@code false} is the escape hatch for a host whose tools insist on writing
     * outside them; it is a decision to record, not a default.
     */
    public static boolean isSandboxReadOnlyRoot() {
        return !"false".equalsIgnoreCase(getOrDefault("SANDBOX_READ_ONLY_ROOT", "true"));
    }

    /**
     * How many runs may be in flight at once. The first version of this comment reasoned from a
     * t3.xlarge (4 vCPU, 16 GiB), but the box this runs on is a t3.large: 2 vCPU and 8 GiB. That
     * earlier figure assumed a different instance type than the one that exists. Measured on the
     * t3.large with the stub model (BENCHMARKS.md, step 5), the harness itself takes 32 runs with no
     * failures, peaking at 95 % CPU with the load script on the same box. That says nothing about
     * sandbox capacity: every container may use 1 CPU and 1 GiB, so 32 runs inside a tool step can
     * commit 32 GiB on an 8 GiB box. Treat 32 as an admission limit that has been shown for runs
     * without containers only, and cap containers separately.
     */
    public static int getMaxConcurrentRuns() {
        return getPositiveInt("MAX_CONCURRENT_RUNS", 32);
    }

    /**
     * Connections the harness keeps to Postgres. Every step of a run reads and writes the run row a
     * few times, so a pool narrower than the runs that can be active at once is the whole harness
     * queueing on ten connections. Default: the run cap plus four, for the lease renewer, the
     * workspace pointer and the request threads. Capped at 64 because a Supabase pooler has its own
     * ceiling and a pool wider than the database allows is worse than a queue.
     */
    public static int getDatabasePoolSize() {
        return resolveDatabasePoolSize(get("DATABASE_POOL_SIZE"), getMaxConcurrentRuns());
    }

    static int resolveDatabasePoolSize(String raw, int maxConcurrentRuns) {
        if (raw != null && !raw.isBlank()) {
            return (int) Math.min(200L, parsePositiveLong("DATABASE_POOL_SIZE", raw, 36L));
        }
        return Math.min(64, Math.max(10, Math.max(1, maxConcurrentRuns) + 4));
    }

    /**
     * How many runs may wait for a free run slot once MAX_CONCURRENT_RUNS are active. Past this the
     * request is refused with a 429 as before; below it the request waits its turn, first come first
     * served, instead of being told to retry. 0 turns the queue off.
     */
    public static int getMaxQueuedRuns() {
        String raw = get("MAX_QUEUED_RUNS");
        if (raw == null || raw.isBlank()) {
            return 64;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("MAX_QUEUED_RUNS must be a non-negative integer, got: " + raw);
        }
    }

    /**
     * The most runs one user may have in flight at once, queued ones included. 0 turns the per-user
     * cap off, which leaves the global one as the only limit and lets whoever arrives first take
     * every slot.
     */
    public static int getMaxRunsPerUser() {
        return parseNonNegativeInt("MAX_RUNS_PER_USER", get("MAX_RUNS_PER_USER"), 4);
    }

    /** The longest a queued run waits for a slot before it is refused with a 429. */
    public static java.time.Duration getRunQueueWait() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("RUN_QUEUE_WAIT_SECONDS", get("RUN_QUEUE_WAIT_SECONDS"), 30L)
        );
    }

    public static String getRunAdmissionStoreMode() {
        return parseAdmissionStoreMode(get("RUN_ADMISSION_STORE"), getRedisUri());
    }

    static String parseAdmissionStoreMode(String raw, String redisUri) {
        if (raw == null || raw.isBlank() || "auto".equalsIgnoreCase(raw.trim())) {
            return (redisUri != null && !redisUri.isBlank()) ? "redis" : "local";
        }
        String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if ("redis".equals(normalized) || "local".equals(normalized)) {
            return normalized;
        }
        throw new IllegalStateException("RUN_ADMISSION_STORE must be auto, redis, or local, got: " + raw);
    }

    public static java.time.Duration getAdmissionSlotTtl() {
        String raw = get("RUN_ADMISSION_SLOT_TTL_SECONDS");
        if (raw != null && !raw.isBlank()) {
            return java.time.Duration.ofSeconds(parsePositiveLong("RUN_ADMISSION_SLOT_TTL_SECONDS", raw, 360L));
        }
        return getRunWallClock().plusSeconds(60L);
    }

    /**
     * Whether the model call streams its output as it is produced. On by default; set
     * STREAM_MODEL_OUTPUT=false to get one response per call as before. Ignored by the stub provider.
     */
    public static boolean isStreamModelOutput() {
        String raw = get("STREAM_MODEL_OUTPUT");
        return raw == null || raw.isBlank() || !"false".equalsIgnoreCase(raw.trim());
    }

    /**
     * How long a model stream may stay silent before the harness closes it and fails the run. The HTTP
     * timeout stops applying once the response headers arrive, so this is the only thing standing
     * between a half-open connection and a run that never ends.
     */
    public static java.time.Duration getStreamIdleTimeout() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("STREAM_IDLE_TIMEOUT_SECONDS", get("STREAM_IDLE_TIMEOUT_SECONDS"), 120L));
    }

    /**
     * Browser origins allowed to call the API cross-origin. Empty by default: the console is served
     * from the same origin as the API, so nothing legitimate needs CORS, and a wildcard would let any
     * page a signed-in user visits read this API's answers.
     */
    public static java.util.List<String> getCorsAllowedOrigins() {
        String raw = get("CORS_ALLOWED_ORIGINS");
        java.util.List<String> origins = new java.util.ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return origins;
        }
        for (String piece : raw.split(",")) {
            String origin = piece.trim();
            if (!origin.isEmpty()) {
                origins.add(origin);
            }
        }
        return origins;
    }

    public static final String MODEL_PROVIDER_OPENAI = "openai";
    public static final String MODEL_PROVIDER_STUB = "stub";

    /**
     * Which model backend runs talk to. {@code openai} is the default. {@code stub} answers from
     * memory after a fixed delay with a fixed token count, so a load test can measure the harness
     * with the provider taken out of the equation.
     *
     * <p>Stub mode is for load tests, never for a real deployment, so it refuses to start when a
     * real key is present unless {@code STUB_MODEL_ALLOW_WITH_KEY=true} says so: a box with a key
     * in its .env is a box with real people on it, and canned answers there would be silent.
     */
    public static String getModelProvider() {
        String provider = parseModelProvider(get("MODEL_PROVIDER"));
        checkStubIsDeliberate(provider, get("OPENAI_API_KEY"), isTrue(get("STUB_MODEL_ALLOW_WITH_KEY")));
        return provider;
    }

    public static boolean isStubModelProvider() {
        return MODEL_PROVIDER_STUB.equals(getModelProvider());
    }

    static String parseModelProvider(String raw) {
        if (raw == null || raw.isBlank()) {
            return MODEL_PROVIDER_OPENAI;
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (MODEL_PROVIDER_OPENAI.equals(value) || MODEL_PROVIDER_STUB.equals(value)) {
            return value;
        }
        throw new IllegalStateException(
                "MODEL_PROVIDER must be " + MODEL_PROVIDER_OPENAI + " or " + MODEL_PROVIDER_STUB
                        + ", got: " + raw
        );
    }

    static void checkStubIsDeliberate(String provider, String apiKey, boolean allowWithKey) {
        if (!MODEL_PROVIDER_STUB.equals(provider) || allowWithKey) {
            return;
        }
        if (apiKey == null || apiKey.isBlank()) {
            return;
        }
        throw new IllegalStateException(
                "MODEL_PROVIDER=stub is set while OPENAI_API_KEY is present. Stub mode answers every "
                        + "request with canned text and fixed token counts, so it must not run where real "
                        + "people are. Set STUB_MODEL_ALLOW_WITH_KEY=true if this really is a load test."
        );
    }

    static boolean isTrue(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return "true".equalsIgnoreCase(trimmed) || "1".equals(trimmed);
    }

    /** How long the stub provider waits before answering, so a load test can pick its own latency. */
    public static long getStubModelDelayMs() {
        return parsePositiveLong("STUB_MODEL_DELAY_MS", get("STUB_MODEL_DELAY_MS"), 250L);
    }

    public static int getStubModelInputTokens() {
        return parsePositiveInt("STUB_MODEL_INPUT_TOKENS", get("STUB_MODEL_INPUT_TOKENS"), 1024);
    }

    /**
     * A command the stub asks {@code run_command} to run on the first step of every run, so a run
     * under the stub reaches the sandbox (a pod or a container) instead of only the model loop. Empty
     * means the stub never calls a tool, which is what it always did before this existed.
     */
    public static String getStubModelToolCommand() {
        String value = get("STUB_MODEL_TOOL_COMMAND");
        return value == null ? "" : value.trim();
    }

    /**
     * The tool the stub calls on the first step of every run. Empty means no tool call at all.
     * {@code run_command} with {@code STUB_MODEL_TOOL_COMMAND} is the short form; anything else is
     * {@code STUB_MODEL_TOOL_NAME} plus the JSON object in {@code STUB_MODEL_TOOL_ARGUMENTS}.
     */
    public static String getStubModelToolName() {
        String value = get("STUB_MODEL_TOOL_NAME");
        if (value != null && !value.isBlank()) {
            return value.trim();
        }
        return getStubModelToolCommand().isEmpty() ? "" : "run_command";
    }

    /** The arguments of that call, as JSON. Built from STUB_MODEL_TOOL_COMMAND when it is a run_command. */
    public static String getStubModelToolArguments() {
        String explicit = get("STUB_MODEL_TOOL_ARGUMENTS");
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        String command = getStubModelToolCommand();
        if (command.isEmpty()) {
            return "{}";
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .createObjectNode().put("command", command).toString();
        } catch (RuntimeException e) {
            return "{}";
        }
    }

    public static int getStubModelOutputTokens() {
        return parsePositiveInt("STUB_MODEL_OUTPUT_TOKENS", get("STUB_MODEL_OUTPUT_TOKENS"), 64);
    }

    public static int getMaxToolSteps() {
        return getPositiveInt("MAX_TOOL_STEPS", 12);
    }

    /**
     * The most sandbox containers that may be alive at once. A container is made on a run's first
     * run_command and kept until the run ends or sits idle for SANDBOX_IDLE_TTL_SECONDS, so this
     * counts runs that have used a tool, not runs that are in flight.
     *
     * <p>The default is 8: on a 2 vCPU, 7.8 GiB t3.large it held 32 concurrent tool-heavy runs at the
     * same 67 runs a minute as no cap at all, with a load average of 10 instead of 27 (BENCHMARKS.md,
     * step 6). The price is waiting: past 8 live containers the next run_command queues for a slot
     * for up to SANDBOX_WAIT_SECONDS, shows it as sandbox_wait_ms on the run, and fails after that.
     *
     * <p>What 8 does not protect against: each container may use SANDBOX_MEMORY (1 GiB), so 8 of them
     * all reaching their limit is 8 GiB on a box that has about 4.8 GiB to spare. The per-container
     * limit kills one runaway, not eight at once. No run in the measured mix got near it (the heaviest
     * step used 385 MiB). Where that matters, set this to 4 (4 GiB fits, and it cost about a fifth of
     * the throughput at 32 runs) or lower SANDBOX_MEMORY and raise this to match.
     */
    public static int getMaxSandboxContainers() {
        return getPositiveInt("MAX_SANDBOX_CONTAINERS", 8);
    }

    /** How long a run waits for a container slot before its tool call fails. */
    public static java.time.Duration getSandboxPermitWait() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("SANDBOX_WAIT_SECONDS", get("SANDBOX_WAIT_SECONDS"), 60L)
        );
    }

    public static java.time.Duration getSandboxIdleTtl() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("SANDBOX_IDLE_TTL_SECONDS", get("SANDBOX_IDLE_TTL_SECONDS"), 45L)
        );
    }

    public static java.time.Duration getSandboxCommandTimeout() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("SANDBOX_COMMAND_TIMEOUT_SECONDS", get("SANDBOX_COMMAND_TIMEOUT_SECONDS"), 60L)
        );
    }

    public static java.time.Duration getRunWallClock() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("RUN_WALL_CLOCK_SECONDS", get("RUN_WALL_CLOCK_SECONDS"), 300L)
        );
    }

    public static java.time.Duration getWorkspaceRetention() {
        return java.time.Duration.ofDays(
                parsePositiveLong("WORKSPACE_RETENTION_DAYS", get("WORKSPACE_RETENTION_DAYS"), 7L)
        );
    }

    public static String getDatabaseUri() {
        String uri = get("SUPABASE_BACKEND_URI");
        if (uri == null || uri.isBlank()) {
            uri = get("DATABASE_URI");
        }
        return (uri != null && !uri.isBlank()) ? uri.trim() : null;
    }

    public static String getRunStoreMode() {
        String mode = get("RUN_STORE");
        if (mode != null && !mode.isBlank()) {
            return mode.trim().toLowerCase(java.util.Locale.ROOT);
        }
        return getDatabaseUri() != null ? "postgres" : "file";
    }

    public static java.time.Duration getRunLeaseTtl() {
        return java.time.Duration.ofSeconds(
                parsePositiveLong("RUN_LEASE_TTL_SECONDS", get("RUN_LEASE_TTL_SECONDS"), 30L)
        );
    }

    public static java.time.Duration getRunLeaseRenewInterval() {
        String raw = get("RUN_LEASE_RENEW_INTERVAL_MS");
        if (raw != null && !raw.isBlank()) {
            return java.time.Duration.ofMillis(parsePositiveLong("RUN_LEASE_RENEW_INTERVAL_MS", raw, 10_000L));
        }
        return java.time.Duration.ofMillis(Math.max(1_000L, getRunLeaseTtl().toMillis() / 3L));
    }

    public static String getRunLeaseStoreMode() {
        return parseLeaseStoreMode(get("RUN_LEASE_STORE"), getRedisUri());
    }

    static String parseLeaseStoreMode(String raw, String redisUri) {
        if (raw == null || raw.isBlank() || "auto".equalsIgnoreCase(raw.trim())) {
            return (redisUri != null && !redisUri.isBlank()) ? "redis" : "postgres";
        }
        String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if ("redis".equals(normalized) || "postgres".equals(normalized)) {
            return normalized;
        }
        throw new IllegalStateException("RUN_LEASE_STORE must be auto, redis, or postgres, got: " + raw);
    }

    public static String getInstanceId() {
        return getOrDefault("INSTANCE_ID", DEFAULT_INSTANCE_ID);
    }

    public static String getRedisUri() {
        String uri = get("REDIS_URI");
        return (uri != null && !uri.isBlank()) ? uri.trim() : null;
    }

    public static String getRedisEventChannelPrefix() {
        return parseChannelPrefix(get("REDIS_EVENT_CHANNEL_PREFIX"));
    }

    static String parseChannelPrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return "agenthandler:run:";
        }
        return raw.trim();
    }

    private static String buildDefaultInstanceId() {
        String host = "harness";
        try {
            host = java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
        }
        return host + "-" + java.util.UUID.randomUUID().toString().substring(0, 8);
    }

    public static long getStaleRunTimeoutMs() {
        return parsePositiveLong("RUN_STALE_TIMEOUT_MS", get("RUN_STALE_TIMEOUT_MS"), 60_000L);
    }

    /**
     * How often a process that stays up looks for runs whose lease expired and marks them
     * INTERRUPTED. Zero turns the sweep off; a harness with the file store has nothing to reclaim
     * from another instance, and one process is all there is.
     */
    public static long getRunReclaimIntervalMs() {
        String raw = get("RUN_RECLAIM_INTERVAL_MS");
        if (raw == null || raw.isBlank()) {
            return 30_000L;
        }
        long parsed;
        try {
            parsed = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("RUN_RECLAIM_INTERVAL_MS must be a whole number, got: " + raw);
        }
        if (parsed < 0L) {
            throw new IllegalStateException("RUN_RECLAIM_INTERVAL_MS must be 0 or more, got: " + parsed);
        }
        return parsed;
    }

    static long parsePositiveLong(String key, String value, long fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        long parsed;
        try {
            parsed = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + " must be a whole number, got: " + value);
        }
        if (parsed < 1L) {
            throw new IllegalStateException(key + " must be at least 1, got: " + parsed);
        }
        return parsed;
    }

    /**
     * How much earlier conversation a new turn may carry before the older turns are cut down to a
     * digest. Roughly four characters to a token.
     */
    public static int getConversationHistoryTokenBudget() {
        return getPositiveInt(
                "CONVERSATION_HISTORY_TOKEN_BUDGET",
                com.agent.app.conversations.ConversationCompactor.DEFAULT_TOKEN_BUDGET
        );
    }

    public static Path getConversationStoreDir() {
        String value = get("CONVERSATIONS_DIR");
        return Path.of(value == null || value.isBlank() ? "conversations" : value.trim());
    }

    public static String getConversationStoreMode() {
        return parseConversationStoreMode(get("CONVERSATION_STORE"), getRunStoreMode());
    }

    static String parseConversationStoreMode(String raw, String runStoreMode) {
        if (raw == null || raw.isBlank() || "auto".equalsIgnoreCase(raw.trim())) {
            return "postgres".equalsIgnoreCase(runStoreMode) ? "postgres" : "file";
        }
        String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if ("postgres".equals(normalized) || "file".equals(normalized)) {
            return normalized;
        }
        throw new IllegalStateException("CONVERSATION_STORE must be auto, postgres, or file, got: " + raw);
    }

    public static String getS3WorkspaceBucket() {
        String value = get("S3_WORKSPACE_BUCKET");
        return (value != null && !value.isBlank()) ? value.trim() : null;
    }

    public static String getS3WorkspacePrefix() {
        String value = getOrDefault("S3_WORKSPACE_PREFIX", "workspaces/");
        return value.endsWith("/") ? value : value + "/";
    }

    public static String getS3Endpoint() {
        String value = get("S3_ENDPOINT");
        return (value != null && !value.isBlank()) ? value.trim() : null;
    }

    public static String getAwsRegion() {
        return getOrDefault("AWS_REGION", "ap-south-1");
    }

    public static String getAwsAccessKeyId() {
        String value = get("AWS_ACCESS_KEY_ID");
        return (value != null && !value.isBlank()) ? value.trim() : null;
    }

    public static String getAwsSecretAccessKey() {
        String value = get("AWS_SECRET_ACCESS_KEY");
        return (value != null && !value.isBlank()) ? value.trim() : null;
    }

    /**
     * How many workspace snapshots are kept per conversation. Each checkpoint writes a whole tarball,
     * so without a limit the bucket grows with every step of every run forever. Older objects are
     * deleted after the pointer moves, which keeps the newest one and enough behind it to go back a
     * turn or two.
     */
    public static int getWorkspaceSnapshotRetention() {
        return (int) Math.min(50L, parsePositiveLong(
                "WORKSPACE_SNAPSHOT_RETENTION", get("WORKSPACE_SNAPSHOT_RETENTION"), 3L));
    }

    public static long getWorkspaceSnapshotMaxBytes() {
        long mb = parsePositiveLong("WORKSPACE_SNAPSHOT_MAX_MB", get("WORKSPACE_SNAPSHOT_MAX_MB"), 256L);
        return mb * 1024L * 1024L;
    }

    public static Path getSandboxWorkspaceDir() {
        String value = get("SANDBOX_WORKSPACE_DIR");
        return Path.of(value == null || value.isBlank() ? "workspaces" : value.trim());
    }

    public static String get(String key) {
        String value = System.getenv(key);
        return (value != null && !value.isBlank()) ? value : DOT_ENV.get(key);
    }

    static int parseNonNegativeInt(String key, String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + " must be a whole number, got: " + value);
        }
        if (parsed < 0) {
            throw new IllegalStateException(key + " must not be negative, got: " + parsed);
        }
        return parsed;
    }

    static int parsePositiveInt(String key, String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + " must be a whole number, got: " + value);
        }
        if (parsed < 1) {
            throw new IllegalStateException(key + " must be at least 1, got: " + parsed);
        }
        return parsed;
    }

    private static int getPositiveInt(String key, int fallback) {
        return parsePositiveInt(key, get(key), fallback);
    }

    private static long getPositiveLong(String key, long fallback) {
        String value = get(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed < 1) {
                throw new IllegalStateException(key + " must be at least 1, got: " + parsed);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + " must be a whole number, got: " + value);
        }
    }

    private static String getOrDefault(String key, String fallback) {
        String value = get(key);
        return (value != null && !value.isBlank()) ? value.trim() : fallback;
    }

    static Map<String, String> loadDotEnv(Path path) {
        Map<String, String> env = new HashMap<>();
        if (!Files.exists(path)) {
            return env;
        }
        try {
            for (String line : Files.readAllLines(path)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq > 0) {
                    String key = line.substring(0, eq).trim();
                    String val = line.substring(eq + 1).trim();
                    if ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'"))) {
                        if (val.length() >= 2) {
                            val = val.substring(1, val.length() - 1);
                        }
                    }
                    env.put(key, val);
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to read .env", e);
        }
        return env;
    }
}
