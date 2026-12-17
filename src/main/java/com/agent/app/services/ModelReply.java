package com.agent.app.services;

import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * One answer from the model, already read: the calls it wants made, the text it finished with, and
 * what it cost. {@code outputText} is null when the reply was only tool calls, and {@code
 * responseId} is empty when the provider returned none.
 */
public record ModelReply(
        String responseId,
        String outputText,
        List<ToolCall> toolCalls,
        Integer inputTokens,
        Integer outputTokens
) {

    /** Reads a Responses API response object. One definition, so a stub cannot drift from the real thing. */
    static ModelReply fromResponse(JsonNode root) {
        JsonNode usage = root.path("usage");
        Integer tokensIn = usage.has("input_tokens") ? usage.path("input_tokens").asInt() : null;
        Integer tokensOut = usage.has("output_tokens") ? usage.path("output_tokens").asInt() : null;
        return new ModelReply(
                root.path("id").asText(),
                outputText(root),
                toolCalls(root),
                tokensIn,
                tokensOut
        );
    }

    private static String outputText(JsonNode root) {
        for (JsonNode item : root.path("output")) {
            if ("message".equals(item.path("type").asText())) {
                for (JsonNode content : item.path("content")) {
                    if ("output_text".equals(content.path("type").asText())) {
                        return content.path("text").asText();
                    }
                }
            }
        }
        return null;
    }

    private static List<ToolCall> toolCalls(JsonNode root) {
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode item : root.path("output")) {
            if (!"function_call".equals(item.path("type").asText())) {
                continue;
            }
            calls.add(new ToolCall(
                    item.path("call_id").asText(),
                    item.path("name").asText(),
                    item.path("arguments").asText("{}"),
                    ToolCallStatus.PENDING,
                    null
            ));
        }
        return calls;
    }
}
