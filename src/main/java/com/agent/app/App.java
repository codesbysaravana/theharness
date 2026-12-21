package com.agent.app;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.agent.app.auth.AuthFilter;
import com.agent.app.auth.AuthVerifier;
import com.agent.app.config.Config;
import com.agent.app.conversations.ConversationMigration;
import com.agent.app.conversations.ConversationStore;
import com.agent.app.conversations.FileConversationStore;
import com.agent.app.conversations.PostgresConversationStore;
import com.agent.app.handlers.ConversationHandler;
import com.agent.app.metrics.HarnessMetrics;
import com.agent.app.metrics.HttpMetricsHandler;
import com.agent.app.handlers.OpenaiHandler;

import com.agent.app.router.DispatcherHandler;
import com.agent.app.router.Router;
import com.agent.app.router.SecurityHeadersHandler;
import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.PostgresDataSource;
import com.agent.app.runs.PostgresRunLeaseStore;
import com.agent.app.runs.PostgresRunStore;
import com.agent.app.runs.RedisRunEventBridge;
import com.agent.app.runs.RedisRunLeaseStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunLeaseStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;
import com.agent.app.services.AdmissionBackend;
import com.agent.app.services.LLMService;
import com.agent.app.services.ModelProviders;
import com.agent.app.services.RedisAdmissionBackend;
import com.agent.app.tools.DockerCommandTool;
import com.agent.app.tools.DockerSandboxExecutor;
import com.agent.app.tools.KubernetesSandboxExecutor;
import com.agent.app.tools.HostFetchTools;
import com.agent.app.tools.SandboxImage;
import com.agent.app.tools.SandboxExecutor;
import com.agent.app.tools.SandboxSpec;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.tools.WorkspaceFileTools;
import com.agent.app.tools.WorkspaceGitTools;
import com.agent.app.tools.WorkspaceScanTools;
import com.agent.app.workspace.S3WorkspaceSnapshotStore;
import com.agent.app.workspace.WorkspaceManager;
import com.agent.app.workspace.WorkspaceSnapshotStore;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.cors.CorsConfig;
import io.netty.handler.codec.http.cors.CorsConfigBuilder;
import io.netty.handler.codec.http.cors.CorsHandler;
import io.netty.util.CharsetUtil;

public class App {
    private static final int port = 8082;
    /** How often a process that stays up prunes expired workspaces, after the startup prune. */
    static final Duration WORKSPACE_PRUNE_INTERVAL = Duration.ofHours(1);

    public static void main(String[] args) throws IOException {
        System.setProperty("java.net.preferIPv4Stack", "true");
        MetricsServer.start();

        WorkspaceManager workspaces = new WorkspaceManager();
        SandboxSpec sandboxSpec = SandboxSpec.fromConfig();
        SandboxExecutor sandboxExecutor = createSandboxExecutor(sandboxSpec);

        ToolRegistry tools = new ToolRegistry();
        tools.register(new Tool(
                "get_current_time",
                "Returns the current server date and time with timezone.",
                null,
                argsNode -> ZonedDateTime.now().toString()
        ));
        WorkspaceFileTools.registerAll(tools, workspaces);
        WorkspaceScanTools.registerAll(tools, workspaces);
        WorkspaceGitTools.registerAll(tools, workspaces);
        for (Tool hostTool : HostFetchTools.createAll(workspaces)) {
            tools.register(hostTool);
        }
        tools.register(DockerCommandTool.create(sandboxSpec, sandboxExecutor, workspaces));

        PostgresDataSource postgresDataSource = null;
        RunLeaseStore leaseStore = null;
        String redisUri = Config.getRedisUri();
        RunStore runStore;
        if ("postgres".equals(Config.getRunStoreMode())) {
            String dbUri = Config.getDatabaseUri();
            if (dbUri == null || dbUri.isBlank()) {
                throw new IllegalStateException("RUN_STORE=postgres requires DATABASE_URI or SUPABASE_BACKEND_URI");
            }
            postgresDataSource = new PostgresDataSource(dbUri);
            postgresDataSource.ensureSchema();
            String leaseMode = Config.getRunLeaseStoreMode();
            if ("redis".equals(leaseMode)) {
                if (redisUri == null || redisUri.isBlank()) {
                    throw new IllegalStateException("RUN_LEASE_STORE=redis requires REDIS_URI");
                }
                leaseStore = new RedisRunLeaseStore(redisUri);
            } else {
                leaseStore = new PostgresRunLeaseStore(postgresDataSource.dataSource(), Clock.systemUTC());
            }
            runStore = new PostgresRunStore(
                    postgresDataSource.dataSource(),
                    leaseStore,
                    Config.getRunLeaseTtl(),
                    Config.getRunLeaseRenewInterval(),
                    Config.getInstanceId(),
                    Clock.systemUTC()
            );
            System.out.println("RunStore: Postgres (instance=" + Config.getInstanceId() + ", lease=" + leaseMode + ")");
        } else {
            runStore = new FileRunStore();
            System.out.println("RunStore: FileRunStore");
        }
        ConversationStore conversationStore;
        if ("postgres".equals(Config.getConversationStoreMode()) && postgresDataSource != null) {
            conversationStore = new PostgresConversationStore(postgresDataSource.dataSource());
            System.out.println("ConversationStore: Postgres");
        } else {
            conversationStore = new FileConversationStore(Config.getConversationStoreDir());
            System.out.println("ConversationStore: FileConversationStore");
        }
        WorkspaceSnapshotStore workspaceSnapshots = null;
        String s3Bucket = Config.getS3WorkspaceBucket();
        if (s3Bucket != null && postgresDataSource != null) {
            workspaceSnapshots = new S3WorkspaceSnapshotStore(
                    postgresDataSource.dataSource(),
                    s3Bucket,
                    Config.getS3WorkspacePrefix(),
                    Config.getAwsRegion(),
                    Config.getS3Endpoint(),
                    Config.getAwsAccessKeyId(),
                    Config.getAwsSecretAccessKey(),
                    Config.getWorkspaceSnapshotMaxBytes(),
                    Config.getWorkspaceSnapshotRetention()
            );
            System.out.println("WorkspaceSnapshots: S3 (bucket=" + s3Bucket + ", prefix=" + Config.getS3WorkspacePrefix() + ")");
        }
        reapOrphanedSandboxes(runStore, sandboxExecutor);
        migrateLegacyRuns(runStore, conversationStore, workspaces);
        pruneExpiredWorkspaces(runStore, workspaces);
        ScheduledExecutorService workspacePruner = scheduleWorkspacePrune(
                () -> pruneExpiredWorkspaces(runStore, workspaces),
                WORKSPACE_PRUNE_INTERVAL.toMillis());
        ScheduledExecutorService runReclaimer = null;
        long reclaimIntervalMs = Config.getRunReclaimIntervalMs();
        // Only the Postgres store has another instance to reclaim from. A file store is one process
        // on one box: a crash there is a restart, and the startup sweep already handles it, while a
        // timer would read every run file on disk to learn nothing.
        if ("postgres".equals(Config.getRunStoreMode()) && reclaimIntervalMs > 0L) {
            runReclaimer = scheduleRunReclaim(
                    () -> {
                        Reclaim reclaim = reapStaleRuns(runStore, System.currentTimeMillis(), Config.getStaleRunTimeoutMs());
                        if (reclaim.interrupted() > 0) {
                            System.out.println("Reclaimed " + reclaim.interrupted()
                                    + " run(s) whose lease had expired");
                        }
                    },
                    reclaimIntervalMs);
        }
        RunEventBus eventBus = new RunEventBus();
        RedisRunEventBridge redisEventBridge = null;
        if (redisUri != null) {
            redisEventBridge = new RedisRunEventBridge(
                    eventBus,
                    redisUri,
                    Config.getRedisEventChannelPrefix(),
                    Config.getInstanceId()
            );
            eventBus.setBridge(redisEventBridge);
            System.out.println("RunEventBus: Redis Pub/Sub enabled (prefix=" + Config.getRedisEventChannelPrefix() + ")");
        }
        AdmissionBackend admissionBackend = null;
        if ("redis".equals(Config.getRunAdmissionStoreMode())) {
            if (redisUri == null || redisUri.isBlank()) {
                throw new IllegalStateException("RUN_ADMISSION_STORE=redis requires REDIS_URI");
            }
            admissionBackend = new RedisAdmissionBackend(redisUri);
            System.out.println("RunAdmission: global Redis queue enabled");
        }
        LLMService llmService = new LLMService(
                tools,
                runStore,
                eventBus,
                workspaces,
                workspaceSnapshots,
                sandboxExecutor,
                conversationStore,
                admissionBackend,
                ModelProviders.fromConfig()
        );
        llmService.enableModelStreaming(Config.isStreamModelOutput());
        // Bound once, here, because the gauges read the one service this process runs.
        HarnessMetrics.bindRunGauges(llmService::activeRuns, llmService::queueDepth);
        Router router = new Router();

        router.addRoute(HttpMethod.GET, "/health", (ctx, req) -> {
            String healthJson = "{\"status\":\"ok\",\"active_runs\":" + llmService.activeRuns()
                    + ",\"max_concurrent_runs\":" + llmService.maxConcurrentRuns()
                    + ",\"queued_runs\":" + llmService.queueDepth()
                    + ",\"max_queued_runs\":" + llmService.maxQueuedRuns()
                    + ",\"max_runs_per_user\":" + llmService.maxRunsPerUser() + "}";
            byte[] bytes = healthJson.getBytes(CharsetUtil.UTF_8);
            FullHttpResponse res = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(bytes));
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpHeaderValues.APPLICATION_JSON);
            res.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            if (HttpUtil.isKeepAlive(req)) {
                res.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
                ctx.writeAndFlush(res);
            } else {
                ctx.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
            }
        });
        
        AuthVerifier authVerifier = new AuthVerifier(Config.getJwtSecret(), Config.getAuthServiceUrl());

        OpenaiHandler chatHandler = new OpenaiHandler(llmService);
        ConversationHandler conversationHandler = new ConversationHandler(llmService.conversations());
        router.addRoute(HttpMethod.GET, "/runs", AuthFilter.requireAuth(authVerifier, chatHandler::listRuns));
        router.addRoute(HttpMethod.GET, "/errors", AuthFilter.requireAuth(authVerifier, chatHandler::listFailures));
        router.addRoute(HttpMethod.GET, "/runs/{id}", AuthFilter.requireAuth(authVerifier, chatHandler::getRun));
        router.addRoute(HttpMethod.GET, "/runs/{id}/events", AuthFilter.requireAuth(authVerifier, chatHandler::streamRunEvents));
        router.addRoute(HttpMethod.POST, "/runs/{id}/cancel", AuthFilter.requireAuth(authVerifier, chatHandler::cancelRun));
        router.addRoute(HttpMethod.GET, "/conversations", AuthFilter.requireAuth(authVerifier, conversationHandler::list));
        router.addRoute(HttpMethod.POST, "/conversations", AuthFilter.requireAuth(authVerifier, conversationHandler::create));
        router.addRoute(HttpMethod.GET, "/conversations/{id}", AuthFilter.requireAuth(authVerifier, conversationHandler::get));
        router.addRoute(HttpMethod.POST, "/chat", AuthFilter.requireAuth(authVerifier, chatHandler));
        router.addRoute(HttpMethod.POST, "/resume", AuthFilter.requireAuth(authVerifier, chatHandler::resume));

        EventLoopGroup bossGroup = new NioEventLoopGroup(1); //for now 1thread acccepts
        EventLoopGroup workerGroup = new NioEventLoopGroup(); //2xCpu cores default

        Runtime.getRuntime().addShutdownHook(
                shutdownHook(llmService, sandboxExecutor, Duration.ofSeconds(10)));

        try {
            ServerBootstrap b = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        protected void initChannel(SocketChannel ch) {
                            ChannelPipeline p = ch.pipeline();
                            p.addLast(new HttpServerCodec()); // bytes -> httpRequest
                            p.addLast(new HttpObjectAggregator(65536)); // chunks httpRequest to FullHttpRequest
                            // Before the dispatcher, so every answer written from a handler passes
                            // through it, including the 401s and 404s that never reach a handler.
                            p.addLast(new SecurityHeadersHandler());
                            CorsHandler cors = createCorsHandler();
                            if (cors != null) {
                                p.addLast(cors);
                            }
                            // After the aggregator so it sees one full request, before the dispatcher so
                            // it is in the pipeline for every answer, including the 404s.
                            p.addLast(new HttpMetricsHandler(router));
                            p.addLast(new DispatcherHandler(router));
                        }
                    });

            ChannelFuture f = b.bind(port).sync();
            System.out.println("Server started on port " + port);
            f.channel().closeFuture().sync(); //server alive, (like a while loop)

        } catch (Exception e) {
            System.out.print(e);
        } finally {
            if (runReclaimer != null) {
                runReclaimer.shutdownNow();
            }
            workspacePruner.shutdownNow();
            sandboxExecutor.close();
            if (redisEventBridge != null) {
                redisEventBridge.close();
            }
            if (admissionBackend != null) {
                admissionBackend.close();
            }
            if (workspaceSnapshots != null) {
                workspaceSnapshots.close();
            }
            if (leaseStore != null) {
                leaseStore.close();
            }
            if (postgresDataSource != null) {
                postgresDataSource.close();
            }
            workerGroup.shutdownGracefully();
            bossGroup.shutdownGracefully();
        }
    }

    /**
     * A harness that dies mid-run leaves stale in-progress records and containers behind. At startup,
     * mark any in-progress/running run whose heartbeat is stale as INTERRUPTED, and remove every
     * sandbox container the earlier process left. Nothing is running in this process yet, so no
     * container can be in use, and one kept for a run that is never resumed would sit outside the
     * MAX_SANDBOX_CONTAINERS count for good. A run that is resumed gets a new container on the same
     * workspace; only files it wrote outside /workspace are lost.
     */
    /**
     * The image every container comes from has to be on the box before the first run asks for one, and
     * building it there is the slow path. A failure is a warning rather than a crash: /health still
     * answers and the reason is in the log, which is easier to read than the same error arriving later
     * as a failed run.
     */
    private static SandboxExecutor createSandboxExecutor(SandboxSpec sandboxSpec) {
        if ("kubernetes".equals(Config.getSandboxBackend())) {
            // A pod pulls its image from the registry the cluster can reach, so there is no local
            // daemon to inspect or build on and the image check has nothing to say here.
            SandboxExecutor executor = new KubernetesSandboxExecutor(
                    sandboxSpec,
                    KubernetesSandboxExecutor.Options.fromConfig(),
                    Config.getSandboxIdleTtl()
            );
            System.out.println("SandboxExecutor: Kubernetes (namespace=" + Config.getSandboxNamespace()
                    + ", pvc=" + Config.getSandboxPvcName()
                    + ", node=" + Config.getSandboxNodeName() + ")");
            return executor;
        }
        ensureSandboxImage();
        System.out.println("SandboxExecutor: Docker");
        return new DockerSandboxExecutor(sandboxSpec, Config.getSandboxIdleTtl());
    }

    private static void ensureSandboxImage() {
        if (!Config.isSandboxImageEnsureEnabled()) {
            return;
        }
        try {
            SandboxImage.Outcome outcome = SandboxImage.ensure(
                    Config.getSandboxImage(),
                    Config.getSandboxImageStore(),
                    Config.getSandboxBuildDir(),
                    DockerSandboxExecutor.dockerBinary()
            );
            System.out.println(outcome.describe());
        } catch (RuntimeException e) {
            System.out.println("WARNING: " + e.getMessage());
        }
    }

    private static void reapOrphanedSandboxes(RunStore runStore, SandboxExecutor sandboxExecutor) {
        reapOrphanedSandboxes(
                runStore,
                System.currentTimeMillis(),
                Config.getStaleRunTimeoutMs(),
                sandboxExecutor::sweepOrphans
        );
    }

    static int reapOrphanedSandboxes(
            RunStore runStore,
            long nowMillis,
            long staleTimeoutMs,
            java.util.function.ToIntFunction<Set<String>> orphanSweeper
    ) {
        Reclaim reclaim = reapStaleRuns(runStore, nowMillis, staleTimeoutMs);
        int reaped = orphanSweeper.applyAsInt(java.util.Set.copyOf(reclaim.liveRunIds()));
        if (reaped > 0) {
            System.out.println("Reaped " + reaped + " sandbox container(s) left behind by an earlier harness process");
        }
        return reaped;
    }

    /** What one reclaim pass found: the runs that are still somebody's, and the ones it interrupted. */
    record Reclaim(Set<String> liveRunIds, int interrupted) {}

    /**
     * Marks every unfinished run whose heartbeat has gone stale as INTERRUPTED, and returns the ids of
     * the runs that are still somebody's: those with a fresh heartbeat, plus the ones this process
     * cannot take the lease for because another instance is holding it.
     *
     * <p>Taking the lease is what makes a reclaim safe. A stale heartbeat alone does not prove the
     * owner is gone: the record only beats when a step writes one, so one long tool call can outlast
     * the timeout. The lease is renewed on its own timer, so a run whose lease this process can take
     * has no live worker behind it, and the epoch bump that comes with taking it fences the old worker
     * out if it ever wakes up.
     */
    static Reclaim reapStaleRuns(RunStore runStore, long nowMillis, long staleTimeoutMs) {
        Set<String> liveRunIds = new HashSet<>();
        int interrupted = 0;
        for (RunRecord record : runStore.listActive()) {
            long heartbeat = record.lastHeartbeatAt > 0L ? record.lastHeartbeatAt : record.startedAt;
            if (nowMillis - heartbeat < staleTimeoutMs) {
                // Its heartbeat is fresh, so it may be running right now in another replica. The
                // sandbox for it belongs to that replica, not to this process's leftovers.
                liveRunIds.add(record.runId);
                continue;
            }
            try (RunStore.RunLock ignored = runStore.acquireLock(record.runId)) {
                RunRecord latest = runStore.load(record.runId).orElse(record);
                long latestHeartbeat = latest.lastHeartbeatAt > 0L ? latest.lastHeartbeatAt : latest.startedAt;
                if ((latest.status == RunStatus.IN_PROGRESS || latest.status == RunStatus.RUNNING)
                        && nowMillis - latestHeartbeat >= staleTimeoutMs) {
                    HarnessMetrics.runFinished(HarnessMetrics.OUTCOME_INTERRUPTED,
                            java.time.Duration.ofMillis(Math.max(0L, nowMillis - latest.startedAt)));
                    latest.status = RunStatus.INTERRUPTED;
                    latest.endedAt = nowMillis;
                    if (latest.error == null || latest.error.isBlank()) {
                        latest.error = "Run interrupted after stale heartbeat";
                    }
                    runStore.save(latest);
                    interrupted++;
                }
            } catch (IllegalStateException heldByLiveOwner) {
                // Another instance holds the lease, so the run is alive there whatever its heartbeat
                // says. Its sandbox is that instance's, not a leftover.
                liveRunIds.add(record.runId);
            }
        }
        return new Reclaim(liveRunIds, interrupted);
    }

    /**
     * Runs written before conversations existed get a conversation of their own and have their
     * workspace directory moved under it, so the rest of the harness only has to know about one shape.
     */
    private static void migrateLegacyRuns(
            RunStore runStore,
            ConversationStore conversationStore,
            WorkspaceManager workspaces
    ) {
        ConversationMigration.Result migrated =
                ConversationMigration.migrate(runStore, conversationStore, workspaces);
        if (migrated.changedAnything()) {
            System.out.println("Migrated " + migrated.conversationsCreated()
                    + " run(s) onto conversations, moved " + migrated.workspacesMoved() + " workspace(s)");
        }
    }

    /**
     * The startup prune runs once, so a process that stays up for months never prunes anything and the
     * disk keeps every workspace past retention. This repeats it: the same shape as the sandbox idle
     * reaper, a daemon thread on a fixed period, so a failure is logged and the next hour tries again
     * rather than taking the harness down.
     */
    /**
     * A process that stays up has to reclaim too. When an instance dies while another keeps serving,
     * its runs stay RUNNING with a lease that has expired, and without this nothing notices until some
     * instance restarts: the client's stream is gone with the dead process and its run never ends.
     */
    static ScheduledExecutorService scheduleRunReclaim(Runnable reclaim, long intervalMillis) {
        if (intervalMillis < 1L) {
            throw new IllegalArgumentException("reclaim interval must be positive");
        }
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "run-reclaimer");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(() -> {
            try {
                reclaim.run();
            } catch (RuntimeException e) {
                System.err.println("Run reclaim failed: " + e.getMessage());
            }
        }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        return scheduler;
    }

    static ScheduledExecutorService scheduleWorkspacePrune(Runnable prune, long intervalMillis) {
        if (intervalMillis < 1L) {
            throw new IllegalArgumentException("prune interval must be positive");
        }
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "workspace-pruner");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(() -> {
            try {
                prune.run();
            } catch (RuntimeException e) {
                System.err.println("Workspace prune failed: " + e.getMessage());
            }
        }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        return scheduler;
    }

    static void pruneExpiredWorkspaces(RunStore runStore, WorkspaceManager workspaces) {
        Set<String> activeIds = new HashSet<>();
        for (RunRecord record : runStore.listAll()) {
            if (record.status == RunStatus.IN_PROGRESS || record.status == RunStatus.RUNNING) {
                if (record.conversationId != null && !record.conversationId.isBlank()) {
                    activeIds.add(record.conversationId);
                }
                activeIds.add(record.runId);
            }
        }
        int pruned = workspaces.pruneExpired(activeIds, System.currentTimeMillis(), Config.getWorkspaceRetention());
        if (pruned > 0) {
            System.out.println("Pruned " + pruned + " expired workspace directory(ies)");
        }
    }

    public static CorsHandler createCorsHandler() {
        return createCorsHandler(Config.getCorsAllowedOrigins());
    }

    /**
     * CORS for the origins the operator named, and nothing at all when they named none. The console
     * is served from the same origin as the API (nginx proxies both), so the default deployment needs
     * no CORS: a wildcard would only let some other page a signed-in user visits read this API.
     */
    public static CorsHandler createCorsHandler(java.util.List<String> allowedOrigins) {
        if (allowedOrigins == null || allowedOrigins.isEmpty()) {
            return null;
        }
        CorsConfigBuilder builder = allowedOrigins.contains("*")
                ? CorsConfigBuilder.forAnyOrigin()
                : CorsConfigBuilder.forOrigins(allowedOrigins.toArray(String[]::new));
        CorsConfig corsConfig = builder
                .allowedRequestMethods(HttpMethod.GET, HttpMethod.POST, HttpMethod.OPTIONS)
                .allowedRequestHeaders(
                        HttpHeaderNames.CONTENT_TYPE.toString(),
                        HttpHeaderNames.AUTHORIZATION.toString(),
                        "Last-Event-ID"
                )
                .build();
        return new CorsHandler(corsConfig);
    }

    /**
     * What a process that is going away tells the runs it was working on.
     *
     * <p>Without this, a deploy or a node drain kills the JVM with runs still RUNNING: their records
     * say RUNNING until the next process sweeps them, their sandboxes outlive the run, and whoever was
     * watching sees a stream that just stops. The runs are marked INTERRUPTED, which is the state that
     * says "this was not the run's fault and it can be resumed", and the hook waits a bounded time for
     * the records to be written before letting the JVM go.
     */
    static Thread shutdownHook(LLMService llmService, SandboxExecutor sandboxExecutor, Duration grace) {
        return new Thread(() -> {
            try {
                int active = llmService.interruptActiveRuns("the harness is shutting down");
                if (active > 0) {
                    System.out.println("Shutdown: marking " + active
                            + " in-flight run(s) INTERRUPTED so they can be resumed");
                    long deadline = System.currentTimeMillis() + grace.toMillis();
                    while (llmService.activeRuns() > 0 && System.currentTimeMillis() < deadline) {
                        try {
                            Thread.sleep(50L);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            } catch (RuntimeException e) {
                System.err.println("Shutdown: could not interrupt in-flight runs: " + e.getMessage());
            } finally {
                try {
                    sandboxExecutor.close();
                } catch (RuntimeException e) {
                    System.err.println("Shutdown: could not close the sandbox executor: " + e.getMessage());
                }
            }
        }, "harness-shutdown");
    }
}