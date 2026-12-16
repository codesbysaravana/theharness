package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.services.LLMService.StubModelSettings;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The stub provider exists so a load test can measure this service with the model provider taken
 * out of it: no network, a fixed wait, a fixed token count.
 */
class StubModelProviderTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void answersFromMemoryWithoutTouchingTheNetwork(@TempDir Path dir) throws Exception {
        List<Long> sleeps = new ArrayList<>();
        AtomicInteger httpAttempts = new AtomicInteger();
        LLMService service = stubService(dir, sleeps, httpAttempts, new StubModelSettings(250L, 1000, 50));

        RunResult result = service.start("run-stub", "hello");

        assertEquals(LLMService.STUB_RESPONSE_TEXT, result.response());
        assertEquals(0, httpAttempts.get(), "the stub must not call the provider");
        assertEquals(List.of(250L), sleeps, "the configured delay is the only wait in the run");
        RunRecord stored = new FileRunStore(dir).load("run-stub").orElseThrow();
        assertEquals(RunStatus.COMPLETED, stored.status);
        assertEquals(1050, stored.totalTokens);
    }

    @Test
    void theStubbedReplyHasTheShapeTheRealApiReturns(@TempDir Path dir) throws Exception {
        List<Long> sleeps = new ArrayList<>();
        AtomicInteger httpAttempts = new AtomicInteger();
        LLMService service = stubService(dir, sleeps, httpAttempts, new StubModelSettings(0L, 1000, 50));

        JsonNode first = service.sendResponsesRequest(mapper.createObjectNode().put("model", "gpt-4o-mini"));
        JsonNode second = service.sendResponsesRequest(mapper.createObjectNode().put("model", "gpt-4o-mini"));

        assertEquals("response", first.path("object").asText());
        assertEquals("completed", first.path("status").asText());
        assertEquals("message", first.path("output").path(0).path("type").asText());
        assertEquals(
                LLMService.STUB_RESPONSE_TEXT,
                first.path("output").path(0).path("content").path(0).path("text").asText()
        );
        assertEquals(1000, first.path("usage").path("input_tokens").asInt());
        assertEquals(50, first.path("usage").path("output_tokens").asInt());
        assertEquals(1050, first.path("usage").path("total_tokens").asInt());
        assertTrue(first.path("id").asText().startsWith("resp_stub_"));
        assertTrue(
                !first.path("id").asText().equals(second.path("id").asText()),
                "each call gets its own response id"
        );
        assertEquals(0, httpAttempts.get());
    }

    private LLMService stubService(
            Path dir,
            List<Long> sleeps,
            AtomicInteger httpAttempts,
            StubModelSettings settings
    ) {
        return new LLMService(
                new NeverCalledHttpClient(httpAttempts),
                null,
                new ToolRegistry(),
                new FileRunStore(dir),
                new RunEventBus(),
                null,
                null,
                4,
                12,
                sleeps::add,
                () -> 0.5,
                settings
        );
    }

    private static final class NeverCalledHttpClient extends HttpClient {
        private final AtomicInteger attempts;

        NeverCalledHttpClient(AtomicInteger attempts) {
            this.attempts = attempts;
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
            attempts.incrementAndGet();
            throw new AssertionError("stub mode must not call the provider");
        }

        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { return null; }
        @Override public SSLParameters sslParameters() { return null; }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h) {
            throw new UnsupportedOperationException();
        }
        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest r,
                HttpResponse.BodyHandler<T> h,
                HttpResponse.PushPromiseHandler<T> p
        ) {
            throw new UnsupportedOperationException();
        }
    }
}
