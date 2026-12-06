package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

class LLMServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void generateAsyncRunsOnVirtualThread() {
        AtomicBoolean ranOnVirtualThread = new AtomicBoolean(false);
        LLMService service = new LLMService(null, "test-key") {
            @Override
            public String generate(String prompt) {
                ranOnVirtualThread.set(Thread.currentThread().isVirtual());
                return "echo:" + prompt;
            }
        };

        String result = service.generateAsync("hello").join();

        assertTrue(ranOnVirtualThread.get());
        assertEquals("echo:hello", result);
    }

    @Test
    void generateAsyncWrapsFailuresInCompletionException() {
        LLMService service = new LLMService(null, "test-key") {
            @Override
            public String generate(String prompt) {
                throw new IllegalArgumentException("bad prompt");
            }
        };

        CompletionException ex = assertThrows(
                CompletionException.class,
                () -> service.generateAsync("").join()
        );
        assertTrue(ex.getCause() instanceof IllegalArgumentException);
    }

    @Test
    void generateExecutesToolCallsAndReturnsFinalText() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool(
                "add",
                "Adds two numbers",
                null,
                args -> String.valueOf(args.path("a").asInt() + args.path("b").asInt())
        ));

        List<ObjectNode> capturedRequests = new ArrayList<>();
        LLMService service = new LLMService(null, "test-key", registry) {
            @Override
            JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                capturedRequests.add(body);
                if (capturedRequests.size() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                {
                                  "type": "function_call",
                                  "call_id": "call_1",
                                  "name": "add",
                                  "arguments": "{\\"a\\":2,\\"b\\":3}"
                                }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            {
                              "type": "message",
                              "content": [
                                { "type": "output_text", "text": "The sum is 5" }
                              ]
                            }
                          ]
                        }
                        """);
            }
        };

        String reply = service.generate("What is 2 + 3?");

        assertEquals("The sum is 5", reply);
        assertEquals(2, capturedRequests.size());
        assertEquals("add", capturedRequests.get(0).path("tools").get(0).path("name").asText());
        assertEquals("resp_1", capturedRequests.get(1).path("previous_response_id").asText());
        assertEquals("function_call_output", capturedRequests.get(1).path("input").get(0).path("type").asText());
        assertEquals("call_1", capturedRequests.get(1).path("input").get(0).path("call_id").asText());
        assertEquals("5", capturedRequests.get(1).path("input").get(0).path("output").asText());
    }
}
