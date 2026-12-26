package com.agent.app.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.agent.app.router.DispatcherHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.InMemoryRunStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.CannedModelProvider;
import com.agent.app.services.LLMService;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

/**
 * The meters a scraper would read, checked through the same global registry the application records
 * into. A SimpleMeterRegistry stands in for Prometheus: if the numbers are here, the Prometheus
 * registry exports them under the same names.
 */
class HarnessMetricsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SimpleMeterRegistry registry;

    @BeforeEach
    void addARegistryToScrape() {
        registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
    }

    @AfterEach
    void removeIt() {
        Metrics.removeRegistry(registry);
        registry.close();
    }

    @Test
    void aRetriedModelCallIsCountedWithTheStatusThatAskedForTheRetry() {
        HarnessMetrics.modelRetry(429);
        HarnessMetrics.modelRetry(429);
        HarnessMetrics.modelRetry(503);

        assertEquals(2.0, registry.get(HarnessMetrics.MODEL_RETRIES).tag("status", "429").counter().count());
        assertEquals(1.0, registry.get(HarnessMetrics.MODEL_RETRIES).tag("status", "503").counter().count());
    }

    @Test
    void aCompletedRunIsCountedOnceWithItsDuration() throws Exception {
        LLMService service = new LLMService(
                new ToolRegistry(),
                new InMemoryRunStore(),
                new CannedModelProvider(body -> answer("done"))
        );

        service.start("run-1", "say something", "user-1");

        assertEquals(1.0, registry.get(HarnessMetrics.RUNS_STARTED).counter().count());
        Timer duration = registry.get(HarnessMetrics.RUN_DURATION)
                .tag("outcome", HarnessMetrics.OUTCOME_COMPLETED)
                .timer();
        assertEquals(1L, duration.count());
        assertNotNull(duration.takeSnapshot().percentileValues());
        assertEquals(1L, registry.get(HarnessMetrics.RUN_ADMISSION_WAIT).timer().count());
    }

    @Test
    void aRunThatThrowsIsCountedAsFailedAndOneThatIsCancelledAsCancelled() throws Exception {
        LLMService failing = new LLMService(
                new ToolRegistry(),
                new InMemoryRunStore(),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("provider is down");
                })
        );
        try {
            failing.start("run-fail", "go", "user-1");
        } catch (RuntimeException expected) {
            // The run failing is the point of this test.
        }

        InMemoryRunStore store = new InMemoryRunStore();
        RunRecord idle = new RunRecord("run-idle", "prompt");
        idle.userId = "user-1";
        store.save(idle);
        LLMService cancelling = new LLMService(new ToolRegistry(), store, new CannedModelProvider(body -> answer("unused")));
        cancelling.cancelRun("run-idle", "user-1");

        assertEquals(1L, registry.get(HarnessMetrics.RUN_DURATION)
                .tag("outcome", HarnessMetrics.OUTCOME_FAILED).timer().count());
        assertEquals(1L, registry.get(HarnessMetrics.RUN_DURATION)
                .tag("outcome", HarnessMetrics.OUTCOME_CANCELLED).timer().count());
    }

    @Test
    void theQueueAndInFlightGaugesReadTheService() throws Exception {
        LLMService service = new LLMService(
                new ToolRegistry(),
                new InMemoryRunStore(),
                new CannedModelProvider(body -> answer("done"))
        );
        HarnessMetrics.bindRunGauges(service::activeRuns, service::queueDepth);

        assertEquals(0.0, registry.get(HarnessMetrics.RUNS_ACTIVE).gauge().value());
        assertEquals(0.0, registry.get(HarnessMetrics.RUN_QUEUE_DEPTH).gauge().value());
    }

    @Test
    void aRequestIsCountedUnderItsRouteTemplateAndStatus() {
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/runs/{id}", (ctx, req) -> {
            byte[] body = "{\"ok\":true}".getBytes(CharsetUtil.UTF_8);
            FullHttpResponse res = new io.netty.handler.codec.http.DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(body));
            res.headers().setInt(io.netty.handler.codec.http.HttpHeaderNames.CONTENT_LENGTH, body.length);
            ctx.writeAndFlush(res);
        });

        EmbeddedChannel channel = new EmbeddedChannel(
                new HttpMetricsHandler(router),
                new DispatcherHandler(router)
        );
        channel.writeInbound(get("/runs/7f3a-anything"));
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();
        assertNotNull(response);
        response.release();

        Timer request = registry.get(HarnessMetrics.HTTP_REQUESTS)
                .tag("method", "GET")
                .tag("route", "/runs/{id}")
                .tag("status", "200")
                .timer();
        assertEquals(1L, request.count());
        assertEquals(0L, registry.find(HarnessMetrics.HTTP_REQUESTS).tag("route", "/runs/7f3a-anything").timers().size(),
                "the run id must never become a label");

        channel.writeInbound(get("/nope"));
        channel.runPendingTasks();
        FullHttpResponse notFound = channel.readOutbound();
        assertNotNull(notFound);
        notFound.release();
        assertEquals(1L, registry.get(HarnessMetrics.HTTP_REQUESTS)
                .tag("route", "unmatched")
                .tag("status", "404")
                .timer()
                .count());
    }

    @Test
    void theCloneMirrorCacheReadsOutOnTheSameEndpointAsEverythingElse() {
        Cache<String, String> mirrors = Caffeine.newBuilder().recordStats().build();
        mirrors.put("a", "a");
        mirrors.getIfPresent("a");
        mirrors.getIfPresent("b");

        HarnessMetrics.bindRepoCache(mirrors::stats, () -> 1L, () -> 4096L, () -> 2L);

        assertEquals(1.0, registry.get(HarnessMetrics.REPO_CACHE_HITS).functionCounter().count());
        assertEquals(1.0, registry.get(HarnessMetrics.REPO_CACHE_MISSES).functionCounter().count());
        assertEquals(1.0, registry.get(HarnessMetrics.REPO_CACHE_EVICTIONS).functionCounter().count());
        assertEquals(0.5, registry.get(HarnessMetrics.REPO_CACHE_HIT_RATE).gauge().value(), 1e-9);
        assertEquals(4096.0, registry.get(HarnessMetrics.REPO_CACHE_WEIGHT).gauge().value(), 1e-9);
        assertEquals(2.0, registry.get(HarnessMetrics.REPO_CACHE_ENTRIES).gauge().value(), 1e-9);
    }

    @Test
    void aSandboxStartupIsTimedFromTheMomentAContainerIsNeeded() {
        HarnessMetrics.sandboxStartup(Duration.ofMillis(250));
        Timer startup = registry.get(HarnessMetrics.SANDBOX_STARTUP).timer();
        assertEquals(1L, startup.count());
        assertEquals(0.25, startup.totalTime(java.util.concurrent.TimeUnit.SECONDS), 0.05);
    }

    /** A Responses API body with one finished message in it. */
    private static ObjectNode answer(String text) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("id", "resp_1");
        ObjectNode message = body.putArray("output").addObject();
        message.put("type", "message");
        message.putArray("content").addObject()
                .put("type", "output_text")
                .put("text", text);
        return body;
    }

    private static FullHttpRequest get(String uri) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
    }
}
