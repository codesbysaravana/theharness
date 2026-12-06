package com.agent.app.services;

import com.agent.app.config.Config;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

public class LLMService {

    private static final URI RESPONSES_URI = URI.create("https://api.openai.com/v1/responses");
    private static final Executor VIRTUAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final int MAX_TOOL_STEPS = 5;

    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final String apiKey;
    private final ToolRegistry toolRegistry;

    public LLMService() {
        this(new ToolRegistry());
    }

    public LLMService(ToolRegistry toolRegistry) {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build(),
                Config.getOpenAiApiKey(),
                toolRegistry);
    }

    LLMService(HttpClient httpClient, String apiKey) {
        this(httpClient, apiKey, new ToolRegistry());
    }

    LLMService(HttpClient httpClient, String apiKey, ToolRegistry toolRegistry) {
        this.httpClient = httpClient;
        this.mapper = new ObjectMapper();
        this.apiKey = apiKey;
        this.toolRegistry = toolRegistry;
    }

    public CompletableFuture<String> generateAsync(String prompt) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return generate(prompt);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public String generate(String prompt) throws Exception {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }

        String previousResponseId = null;
        ArrayNode pendingOutputs = null;

        for (int step = 0; step < MAX_TOOL_STEPS; step++) {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", "gpt-5-nano");
            if (!toolRegistry.isEmpty()) {
                body.set("tools", toolRegistry.toToolsJson(mapper));
            }
            if (previousResponseId == null) {
                body.put("input", prompt);
            } else {
                body.put("previous_response_id", previousResponseId);
                body.set("input", pendingOutputs);
            }

            JsonNode root = sendResponsesRequest(body);
            ArrayNode toolOutputs = executeToolCalls(root);

            if (toolOutputs.isEmpty()) {
                return extractOutputText(root);
            }

            previousResponseId = root.path("id").asText();
            pendingOutputs = toolOutputs;
        }

        throw new RuntimeException("Exceeded max tool call steps (" + MAX_TOOL_STEPS + ")");
    }

    JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(RESPONSES_URI)
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RuntimeException(
                    "OpenAI API error (" + response.statusCode() + "): " + response.body()
            );
        }

        return mapper.readTree(response.body());
    }

    private ArrayNode executeToolCalls(JsonNode root) {
        ArrayNode outputs = mapper.createArrayNode();
        for (JsonNode item : root.path("output")) {
            if (!"function_call".equals(item.path("type").asText())) {
                continue;
            }
            String name = item.path("name").asText();
            String callId = item.path("call_id").asText();
            String rawArgs = item.path("arguments").asText("{}");

            String result = runTool(name, rawArgs);

            ObjectNode outputItem = mapper.createObjectNode();
            outputItem.put("type", "function_call_output");
            outputItem.put("call_id", callId);
            outputItem.put("output", result);
            outputs.add(outputItem);
        }
        return outputs;
    }

    private String runTool(String name, String rawArgs) {
        Tool tool = toolRegistry.get(name);
        if (tool == null) {
            return "Unknown tool: " + name;
        }
        try {
            JsonNode args = (rawArgs == null || rawArgs.isBlank())
                    ? mapper.createObjectNode()
                    : mapper.readTree(rawArgs);
            return tool.handler().apply(args);
        } catch (Exception e) {
            return "Tool error: " + e.getMessage();
        }
    }

    private String extractOutputText(JsonNode root) {
        for (JsonNode item : root.path("output")) {
            if ("message".equals(item.path("type").asText())) {
                for (JsonNode content : item.path("content")) {
                    if ("output_text".equals(content.path("type").asText())) {
                        return content.path("text").asText();
                    }
                }
            }
        }
        throw new RuntimeException("No text returned by OpenAI");
    }
}
