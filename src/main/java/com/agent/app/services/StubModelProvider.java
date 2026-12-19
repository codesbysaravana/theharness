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

    /**
     * The stub's fixed cost per call: one wait, one input count, one output count, and optionally one
     * tool call. A non-empty {@code toolCommand} makes the first step of every run a
     * {@code run_command} call, so a run under the stub reaches the sandbox instead of only the model
     * loop; the step after the tool result is the text answer.
     */
    public record Settings(long delayMs, int inputTokens, int outputTokens, String toolName, String toolArguments) {
        public Settings {
            if (delayMs < 0L) {
                throw new IllegalArgumentException("delayMs must not be negative");
            }
            if (inputTokens < 1 || outputTokens < 1) {
                throw new IllegalArgumentException("token counts must be at least 1");
            }
            toolName = toolName == null ? "" : toolName.trim();
            toolArguments = toolArguments == null || toolArguments.isBlank() ? "{}" : toolArguments.trim();
        }

        /** A stub that never calls a tool. */
        public Settings(long delayMs, int inputTokens, int outputTokens) {
            this(delayMs, inputTokens, outputTokens, "", "{}");
        }

        /** A stub that calls one run_command. */
        public Settings(long delayMs, int inputTokens, int outputTokens, String toolCommand) {
            this(delayMs, inputTokens, outputTokens,
                    toolCommand == null || toolCommand.isBlank() ? "" : "run_command",
                    toolCommand == null || toolCommand.isBlank() ? "{}" : "{\"command\":"
                            + new com.fasterxml.jackson.databind.ObjectMapper()
                                    .createObjectNode().put("command", toolCommand).toString() + "}");
        }

        static Settings fromConfig() {
            return new Settings(
                    Config.getStubModelDelayMs(),
                    Config.getStubModelInputTokens(),
                    Config.getStubModelOutputTokens(),
                    Config.getStubModelToolName(),
                    Config.getStubModelToolArguments()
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
        return ModelReply.fromResponse(responseJson(request == null ? null : request.previousResponseId()));
    }

    /**
     * The stub's answer: the shape the real Responses API returns, after a fixed wait, with a fixed
     * token count. Read back through the same parser the real provider uses.
     */
    JsonNode responseJson(String previousResponseId) throws InterruptedException {
        try {
            sleeper.sleep(settings.delayMs());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }

        ObjectNode root = mapper.createObjectNode();
        String id = "resp_stub_" + calls.incrementAndGet();
        root.put("id", id);
        root.put("object", "response");
        root.put("status", "completed");
        // The first step of a run carries no previous response id, so that is where the tool call
        // goes: one call, then the answer, which is the shortest run that still has a tool in it.
        if (!settings.toolName().isEmpty() && previousResponseId == null) {
            ObjectNode call = root.putArray("output").addObject();
            call.put("type", "function_call");
            call.put("id", "fc_stub_" + id);
            call.put("call_id", "call_stub_" + id);
            call.put("name", settings.toolName());
            call.put("arguments", settings.toolArguments());
        } else {
            ObjectNode message = root.putArray("output").addObject();
            message.put("type", "message");
            message.put("role", "assistant");
            message.putArray("content").addObject()
                    .put("type", "output_text")
                    .put("text", RESPONSE_TEXT);
        }
        ObjectNode usage = root.putObject("usage");
        usage.put("input_tokens", settings.inputTokens());
        usage.put("output_tokens", settings.outputTokens());
        usage.put("total_tokens", settings.inputTokens() + settings.outputTokens());
        return root;
    }
}
