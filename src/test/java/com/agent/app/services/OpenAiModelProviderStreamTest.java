package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLSession;

import org.junit.jupiter.api.Test;

/**
 * The stream is the one place a model call can hang with nothing to interrupt it: the HTTP timeout
 * stops applying once the response headers arrive, and a server that opens a stream and then goes
 * quiet leaves the read blocked for as long as the process lives. These tests hold a stream open and
 * prove the provider gives up on its own.
 */
class OpenAiModelProviderStreamTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void aStreamThatGoesSilentIsClosedAndTheCallFails() {
        CountDownLatch released = new CountDownLatch(1);
        SilentAfterFirstLine stream = new SilentAfterFirstLine(
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"hel\"}\n\n", released);
        OpenAiModelProvider provider = providerWith(stream, Duration.ofMillis(300));

        long started = System.currentTimeMillis();
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> provider.call(request()));
        long elapsed = System.currentTimeMillis() - started;

        assertTrue(failure.getMessage().contains("sent nothing for"), failure.getMessage());
        assertTrue(elapsed < 10_000L, "the call gave up on its own instead of waiting for the server");
        assertTrue(stream.closed, "the stalled stream was closed rather than abandoned open");
        released.countDown();
    }

    @Test
    void aStreamThatKeepsTalkingIsNotCutOff() throws Exception {
        String events = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}\n\n"
                + "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"output\":["
                + "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"hi there\"}]}]}}\n\n";
        OpenAiModelProvider provider = providerWith(new ByteArrayInputStream(events.getBytes(StandardCharsets.UTF_8)),
                Duration.ofMillis(300));

        ModelReply reply = provider.call(request());

        assertNotNull(reply);
        assertEquals("hi there", reply.outputText());
    }

    private OpenAiModelProvider providerWith(InputStream body, Duration idleTimeout) {
        HttpClient client = HttpClient.newHttpClient();
        return new OpenAiModelProvider(client, "test-key", "gpt-test", "", ms -> { },
                () -> 0.5d, idleTimeout) {
            @Override
            protected HttpResponse<InputStream> sendStreamingRequest(HttpRequest request) {
                return new FakeStreamResponse(body);
            }
        };
    }

    private ModelRequest request() {
        ObjectNode input = mapper.createObjectNode();
        input.put("role", "user");
        input.put("content", "say hi");
        return new ModelRequest("instructions", null, input, null, null, null, (kind, text) -> { });
    }

    /** One line, then silence: what a half-open connection to the model looks like. */
    private static final class SilentAfterFirstLine extends InputStream {
        private final byte[] first;
        private final CountDownLatch released;
        private int offset;
        private volatile boolean closed;

        SilentAfterFirstLine(String firstLine, CountDownLatch released) {
            this.first = firstLine.getBytes(StandardCharsets.UTF_8);
            this.released = released;
        }

        @Override
        public int read() throws IOException {
            if (offset < first.length) {
                return first[offset++] & 0xff;
            }
            try {
                released.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            throw new IOException("stream closed");
        }

        @Override
        public void close() {
            closed = true;
            released.countDown();
        }
    }

    private static final class FakeStreamResponse implements HttpResponse<InputStream> {
        private final InputStream body;

        FakeStreamResponse(InputStream body) {
            this.body = body;
        }

        @Override
        public int statusCode() {
            return 200;
        }

        @Override
        public HttpRequest request() {
            return null;
        }

        @Override
        public java.util.Optional<HttpResponse<InputStream>> previousResponse() {
            return java.util.Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of(), (a, b) -> true);
        }

        @Override
        public InputStream body() {
            return body;
        }

        @Override
        public java.util.Optional<javax.net.ssl.SSLSession> sslSession() {
            return java.util.Optional.empty();
        }

        @Override
        public java.net.URI uri() {
            return java.net.URI.create("https://api.openai.com/v1/responses");
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
