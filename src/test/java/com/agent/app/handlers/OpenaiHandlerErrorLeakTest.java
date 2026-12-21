package com.agent.app.handlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.router.DispatcherHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.RunRecord;
import com.agent.app.services.CannedModelProvider;
import com.agent.app.services.LLMService;
import com.agent.app.tools.ToolRegistry;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

/**
 * A 500 is the harness's own failure, and its message is written by whatever threw: a JDBC URL with
 * the password in it, a file path, a host name. None of that belongs in an HTTP answer.
 */
class OpenaiHandlerErrorLeakTest {

    private static final String SECRET_IN_MESSAGE =
            "jdbc:postgresql://db.internal:5432/theharness?password=hunter2 at /srv/harness/runs";

    @Test
    void aServerErrorDoesNotEchoTheInternalMessage() {
        OpenaiHandler handler = new OpenaiHandler(
                serviceReturning(CompletableFuture.failedFuture(new RuntimeException(SECRET_IN_MESSAGE))));
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/runs", handler::listRuns);
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));

        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs"));
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();
        String body = response.content().toString(CharsetUtil.UTF_8);

        assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, response.status());
        assertFalse(body.contains("hunter2"), body);
        assertFalse(body.contains("/srv/harness"), body);
        assertTrue(body.contains("Internal server error"), body);
        response.release();
        channel.finish();
    }

    @Test
    void aClientErrorStillSaysWhatWasWrong() {
        OpenaiHandler handler = new OpenaiHandler(serviceReturning(
                CompletableFuture.failedFuture(new IllegalArgumentException("limit must be at least 1"))));
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/runs", handler::listRuns);
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));

        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs"));
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();
        String body = response.content().toString(CharsetUtil.UTF_8);

        assertEquals(HttpResponseStatus.BAD_REQUEST, response.status());
        assertTrue(body.contains("limit must be at least 1"), body);
        response.release();
        channel.finish();
    }

    @Test
    void aModelProviderFailureIsAnsweredWithWhatTheProviderSaid() {
        OpenaiHandler handler = new OpenaiHandler(serviceReturning(CompletableFuture.failedFuture(
                new com.agent.app.services.ModelCallException("OpenAI API error (429): rate limit reached"))));
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/runs", handler::listRuns);
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));

        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs"));
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();
        String body = response.content().toString(CharsetUtil.UTF_8);

        assertEquals(HttpResponseStatus.BAD_GATEWAY, response.status());
        assertTrue(body.contains("rate limit reached"), body);
        response.release();
        channel.finish();
    }

    @Test
    void aDatabaseOutageIsAnsweredWithATryAgainRatherThanA500() {
        java.sql.SQLTransientConnectionException poolEmpty =
                new java.sql.SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out");
        OpenaiHandler handler = new OpenaiHandler(serviceReturning(CompletableFuture.failedFuture(
                new IllegalStateException("Failed to record fencing epoch in Postgres for run: r1", poolEmpty))));
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/runs", handler::listRuns);
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));

        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs"));
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();

        assertEquals(HttpResponseStatus.SERVICE_UNAVAILABLE, response.status());
        response.release();
        channel.finish();
    }

    private LLMService serviceReturning(CompletableFuture<List<RunRecord>> answer) {
        return new LLMService(new ToolRegistry(), new com.agent.app.runs.InMemoryRunStore(),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("no model call expected");
                })) {
            @Override
            public CompletableFuture<List<RunRecord>> listRunsAsync() {
                return answer;
            }
        };
    }
}
