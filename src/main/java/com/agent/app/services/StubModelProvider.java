package com.agent.app.services;

import com.agent.app.config.Config;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A model that answers from memory: the shape the real Responses API returns, after a fixed wait,
 * with a fixed token count, so a load test measures this harness and nothing upstream of it. It
 * holds no HTTP client at all, which is what makes "no network" true by construction.
 */
public final class StubModelProvider implements ModelProvider {

    /** What the stub says, so nobody mistakes a stubbed run for a real one in a trace. */
    static final String RESPONSE_TEXT = "stub model response";

    /** The stub's fixed cost per call: one wait, one input count, one output count. */
    public record Settings(long delayMs, int inputTokens, int outputTokens) {
        public Settings {
            if (delayMs < 0L) {
                throw new IllegalArgumentException("delayMs must not be negative");
            }
            if (inputTokens < 1 || outputTokens < 1) {
                throw new IllegalArgumentException("token counts must be at least 1");
            }
        }

        static Settings fromConfig() {
            return new Settings(
                    Config.getStubModelDelayMs(),
                    Config.getStubModelInputTokens(),
                    Config.getStubModelOutputTokens()
            );
        }
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final Settings settings;
    private final BackoffSleeper sleeper;
    private final AtomicLong calls = new AtomicLong();

    StubModelProvider(Settings settings, BackoffSleeper sleeper) {
        this.settings = settings;
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
    }

    @Override
    public String modelName() {
        return Config.getModelName();
    }

    @Override
    public ModelReply call(ModelRequest request) throws Exception {
        return ModelReply.fromResponse(responseJson());
    }

    /**
     * The stub's answer: the shape the real Responses API returns, after a fixed wait, with a fixed
     * token count. Read back through the same parser the real provider uses.
     */
    JsonNode responseJson() throws InterruptedException {
        try {
            sleeper.sleep(settings.delayMs());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }

        ObjectNode root = mapper.createObjectNode();
        root.put("id", "resp_stub_" + calls.incrementAndGet());
        root.put("object", "response");
        root.put("status", "completed");
        ObjectNode message = root.putArray("output").addObject();
        message.put("type", "message");
        message.put("role", "assistant");
        message.putArray("content").addObject()
                .put("type", "output_text")
                .put("text", RESPONSE_TEXT);
        ObjectNode usage = root.putObject("usage");
        usage.put("input_tokens", settings.inputTokens());
        usage.put("output_tokens", settings.outputTokens());
        usage.put("total_tokens", settings.inputTokens() + settings.outputTokens());
        return root;
    }
}
