package com.agent.app.services;

import com.agent.app.config.Config;
import com.agent.app.metrics.HarnessMetrics;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.DoubleSupplier;

/**
 * The OpenAI Responses API. It builds the request body, sends it, retries what is worth retrying,
 * streams when the run asked for deltas, and reads the reply into a {@link ModelReply}. The service
 * sees none of that.
 */
public class OpenAiModelProvider implements ModelProvider {

    private static final URI RESPONSES_URI = URI.create("https://api.openai.com/v1/responses");
    private static final int MAX_HTTP_RETRIES = 3;
    private static final long INITIAL_BACKOFF_MS = 500L;
    private static final long MAX_RETRY_AFTER_MS = 10_000L;
    private static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(429, 500, 502, 503);

    /**
     * Closes a stream that has gone quiet. A response header arriving is not the same as a response
     * finishing: the HTTP timeout stops applying once the headers are in, so without this a server
     * that opens a stream and then says nothing holds the run's virtual thread, and the run slot it
     * sits in, until the process is restarted.
     */
    private static final ScheduledExecutorService STREAM_WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "model-stream-watchdog");
                thread.setDaemon(true);
                return thread;
            });

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient;
    private final String apiKey;
    private final String modelName;
    private final String reasoningEffort;
    private final BackoffSleeper sleeper;
    private final DoubleSupplier jitterSource;
    private final Duration streamIdleTimeout;

    public OpenAiModelProvider(HttpClient httpClient, String apiKey) {
        this(
                httpClient,
                apiKey,
                Config.getModelName(),
                Config.getReasoningEffort(),
                Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble(),
                Config.getStreamIdleTimeout()
        );
    }

    public OpenAiModelProvider(
            HttpClient httpClient,
            String apiKey,
            String modelName,
            String reasoningEffort,
            BackoffSleeper sleeper,
            DoubleSupplier jitterSource
    ) {
        this(httpClient, apiKey, modelName, reasoningEffort, sleeper, jitterSource, Config.getStreamIdleTimeout());
    }

    public OpenAiModelProvider(
            HttpClient httpClient,
            String apiKey,
            String modelName,
            String reasoningEffort,
            BackoffSleeper sleeper,
            DoubleSupplier jitterSource,
            Duration streamIdleTimeout
    ) {
        this.httpClient = httpClient;
        this.apiKey = apiKey;
        this.modelName = modelName;
        this.reasoningEffort = reasoningEffort;
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
        this.jitterSource = jitterSource != null ? jitterSource : () -> ThreadLocalRandom.current().nextDouble();
        this.streamIdleTimeout = streamIdleTimeout != null && !streamIdleTimeout.isNegative()
                && !streamIdleTimeout.isZero()
                ? streamIdleTimeout
                : Duration.ofSeconds(120);
    }

    @Override
    public String modelName() {
        return modelName;
    }

    @Override
    public ModelReply call(ModelRequest request) throws Exception {
        ObjectNode body = buildBody(request);
        JsonNode root = request.deltaSink() != null
                ? streamResponsesRequest(body, request.deltaSink(), request.deadline())
                : sendResponsesRequest(body, request.deadline());
        return ModelReply.fromResponse(root);
    }

    /**
     * The request body as the Responses API takes it. Both the real provider and a test that wants to
     * look at the wire go through here, so there is one definition of what a request looks like.
     */
    ObjectNode buildBody(ModelRequest request) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", modelName);
        body.put("instructions", request.instructions());
        String effort = reasoningEffort;
        if (effort != null && !effort.isBlank()) {
            ObjectNode reasoning = body.putObject("reasoning");
            reasoning.put("effort", effort.trim());
            reasoning.put("summary", "auto");
        }
        if (request.tools() != null) {
            body.set("tools", request.tools());
        }
        if (request.previousResponseId() == null) {
            body.set("input", request.seedInput());
        } else {
            body.put("previous_response_id", request.previousResponseId());
            body.set("input", request.toolOutputs());
        }
        return body;
    }

    private JsonNode sendResponsesRequest(ObjectNode body, ModelRequest.Deadline deadline) throws Exception {
        long remainingMs = deadline != null ? deadline.remainingMs() : 60_000L;
        HttpRequest request = HttpRequest.newBuilder()
                .uri(RESPONSES_URI)
                .timeout(Duration.ofMillis(Math.min(60_000L, Math.max(1_000L, remainingMs))))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        for (int attempt = 0; ; attempt++) {
            if (deadline != null && deadline.passed()) {
                throw new ModelCallException(deadline.message());
            }
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();

            if (status >= 200 && status < 300) {
                return mapper.readTree(response.body());
            }

            if (!RETRYABLE_STATUS_CODES.contains(status) || attempt >= MAX_HTTP_RETRIES) {
                throw new ModelCallException(
                        "OpenAI API error (" + status + "): " + response.body()
                );
            }

            long delayMs = computeBackoffMs(attempt, response);
            if (deadline != null && deadline.now().getAsLong() + delayMs >= deadline.epochMs()) {
                throw new ModelCallException(deadline.message());
            }
            HarnessMetrics.modelRetry(status);
            try {
                sleeper.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }
    }

    /**
     * The same call with stream=true: the model's text and reasoning go to the sink as they arrive,
     * and the finished response object (the same shape the plain call returns) is the result. A
     * stream that ends without a finished response is an error, never a half answer.
     */
    private JsonNode streamResponsesRequest(
            ObjectNode body,
            BiConsumer<String, String> sink,
            ModelRequest.Deadline deadline
    ) throws Exception {
        ObjectNode streamBody = body.deepCopy();
        streamBody.put("stream", true);

        long remainingMs = deadline != null ? deadline.remainingMs() : 60_000L;
        HttpRequest request = HttpRequest.newBuilder()
                .uri(RESPONSES_URI)
                .timeout(Duration.ofMillis(Math.min(60_000L, Math.max(1_000L, remainingMs))))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(streamBody)))
                .build();

        for (int attempt = 0; ; attempt++) {
            if (deadline != null && deadline.passed()) {
                throw new ModelCallException(deadline.message());
            }
            HttpResponse<InputStream> response = sendStreamingRequest(request);
            int status = response.statusCode();

            if (status >= 200 && status < 300) {
                try (InputStream in = response.body()) {
                    return readResponseStream(in, sink, deadline);
                }
            }

            String errorBody;
            try (InputStream in = response.body()) {
                errorBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!RETRYABLE_STATUS_CODES.contains(status) || attempt >= MAX_HTTP_RETRIES) {
                throw new ModelCallException("OpenAI API error (" + status + "): " + errorBody);
            }
            long delayMs = computeBackoffMs(attempt, response);
            if (deadline != null && deadline.now().getAsLong() + delayMs >= deadline.epochMs()) {
                throw new ModelCallException(deadline.message());
            }
            HarnessMetrics.modelRetry(status);
            try {
                sleeper.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }
    }

    /** The streaming send, separate so a test can hand back a canned event stream. */
    protected HttpResponse<InputStream> sendStreamingRequest(HttpRequest request) throws Exception {
        return httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    /** Reads server-sent events from a Responses API stream and returns the finished response object. */
    JsonNode readResponseStream(InputStream in, BiConsumer<String, String> sink, ModelRequest.Deadline deadline)
            throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder data = new StringBuilder();
        JsonNode finished = null;
        AtomicBoolean stalled = new AtomicBoolean(false);
        // One guard, re-armed on every line the server sends: it fires only when the stream has been
        // silent for the whole idle window, which is what a half-open connection looks like.
        AtomicReference<ScheduledFuture<?>> guard = new AtomicReference<>();
        Runnable arm = () -> guard.set(STREAM_WATCHDOG.schedule(() -> {
            stalled.set(true);
            closeQuietly(in);
        }, streamIdleTimeout.toMillis(), TimeUnit.MILLISECONDS));
        arm.run();
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                ScheduledFuture<?> pending = guard.getAndSet(null);
                if (pending != null) {
                    pending.cancel(false);
                }
                arm.run();
                if (deadline != null && deadline.passed()) {
                    throw new ModelCallException(deadline.message());
                }
                if (line.isEmpty()) {
                    JsonNode done = handleStreamEvent(data.toString(), sink);
                    data.setLength(0);
                    if (done != null) {
                        finished = done;
                    }
                } else if (line.startsWith("data:")) {
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).stripLeading());
                }
            }
        } catch (IOException readFailure) {
            if (stalled.get()) {
                throw new ModelCallException("The model stream sent nothing for "
                        + streamIdleTimeout.toSeconds() + "s, so the connection was closed and this run failed");
            }
            throw readFailure;
        } finally {
            ScheduledFuture<?> pending = guard.getAndSet(null);
            if (pending != null) {
                pending.cancel(false);
            }
        }
        if (data.length() > 0) {
            JsonNode done = handleStreamEvent(data.toString(), sink);
            if (done != null) {
                finished = done;
            }
        }
        if (finished == null) {
            throw new ModelCallException("The model stream ended without a completed response");
        }
        return finished;
    }

    private JsonNode handleStreamEvent(String data, BiConsumer<String, String> sink) throws IOException {
        if (data.isBlank() || "[DONE]".equals(data.trim())) {
            return null;
        }
        JsonNode event = mapper.readTree(data);
        switch (event.path("type").asText()) {
            case "response.output_text.delta" -> sink.accept("text", event.path("delta").asText(""));
            case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                    sink.accept("reasoning", event.path("delta").asText(""));
            case "response.completed", "response.incomplete" -> {
                return event.path("response");
            }
            case "response.failed" -> throw new ModelCallException(
                    "OpenAI API error: " + event.path("response").path("error").path("message").asText("response failed"));
            case "error" -> throw new ModelCallException(
                    "OpenAI API error: " + event.path("message").asText(event.path("error").path("message").asText("stream error")));
            default -> { }
        }
        return null;
    }

    private long computeBackoffMs(int attempt, HttpResponse<?> response) {
        long windowMs = INITIAL_BACKOFF_MS << attempt;
        long halfWindowMs = windowMs / 2;
        double sample = Math.max(0.0, Math.min(1.0, jitterSource.getAsDouble()));
        long jitteredMs = halfWindowMs + Math.round(sample * (windowMs - halfWindowMs));

        if (response.statusCode() == 429) {
            long retryAfterMs = parseRetryAfterMs(response.headers().firstValue("Retry-After").orElse(null));
            if (retryAfterMs > jitteredMs) {
                return Math.min(retryAfterMs, MAX_RETRY_AFTER_MS);
            }
        }
        return jitteredMs;
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
            // The stream is being abandoned; a failure to close it changes nothing.
        }
    }

    private static long parseRetryAfterMs(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return 0L;
        }
        try {
            long seconds = Long.parseLong(headerValue.trim());
            return seconds > 0 ? seconds * 1000L : 0L;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }
}
