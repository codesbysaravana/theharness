package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.conversations.ConversationRecord;
import com.agent.app.conversations.ConversationService;
import com.agent.app.conversations.FileConversationStore;
import com.agent.app.conversations.Turn;
import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the first model call of a turn carries: the conversation before it, and nothing a tool said.
 */
class LLMServiceHistoryTest {

    private static final String TOOL_MARKER = "TOOL-OUTPUT-MUST-NOT-BE-REPLAYED";

    private final ObjectMapper mapper = new ObjectMapper();

    private static String repeat(String unit, int length) {
        StringBuilder sb = new StringBuilder(length + unit.length());
        while (sb.length() < length) {
            sb.append(unit);
        }
        return sb.substring(0, length);
    }

    private LLMService service(
            Path tempDir,
            FileConversationStore conversationStore,
            List<ObjectNode> requests,
            String finalText
    ) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("note", "Pretends to do something.", null, (ctx, args) -> TOOL_MARKER));

        return new LLMService(
                null,
                "test-key",
                registry,
                new FileRunStore(tempDir.resolve("runs")),
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                null,
                conversationStore
        ) {
            int calls = 0;

            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                calls++;
                requests.add(body);
                if (calls % 2 == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_tool_%d",
                              "output": [
                                { "type": "function_call", "call_id": "call_%d", "name": "note", "arguments": "{}" }
                              ]
                            }
                            """.formatted(calls, calls));
                }
                return mapper.readTree("""
                        {
                          "id": "resp_msg_%d",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "%s" } ] }
                          ]
                        }
                        """.formatted(calls, finalText));
            }
        };
    }

    @Test
    void theFirstTurnSendsJustThePrompt(@TempDir Path tempDir) throws Exception {
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        ConversationService conversations = new ConversationService(conversationStore);
        ConversationRecord conversation = conversations.create("user-1", "first question");
        List<ObjectNode> requests = new ArrayList<>();

        service(tempDir, conversationStore, requests, "answer one")
                .start("run-1", "first question", "user-1", conversation.conversationId);

        JsonNode input = requests.get(0).get("input");
        assertTrue(input.isTextual(), "with nothing behind it, the prompt goes in on its own");
        assertEquals("first question", input.asText());
    }

    @Test
    void anEarlierTurnIsCarriedAsTextAndItsToolOutputIsNot(@TempDir Path tempDir) throws Exception {
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        ConversationService conversations = new ConversationService(conversationStore);
        ConversationRecord conversation = conversations.create("user-1", "first question");
        LLMService service = service(tempDir, conversationStore, new ArrayList<>(), "answer one");
        service.start("run-1", "first question", "user-1", conversation.conversationId);

        List<ObjectNode> requests = new ArrayList<>();
        RunResult second = service(tempDir, conversationStore, requests, "answer two")
                .start("run-2", "second question", "user-1", conversation.conversationId);

        assertEquals("answer two", second.response());
        JsonNode input = requests.get(0).get("input");
        assertTrue(input.isArray(), "a turn with history sends the history as input items");
        assertEquals(3, input.size());
        assertEquals("user", input.get(0).path("role").asText());
        assertEquals("first question", input.get(0).path("content").get(0).path("text").asText());
        assertEquals("assistant", input.get(1).path("role").asText());
        assertEquals("answer one", input.get(1).path("content").get(0).path("text").asText());
        assertEquals("output_text", input.get(1).path("content").get(0).path("type").asText());
        assertEquals("user", input.get(2).path("role").asText());
        assertEquals("second question", input.get(2).path("content").get(0).path("text").asText());

        assertFalse(requests.get(0).toString().contains(TOOL_MARKER),
                "a tool result from an earlier turn must never be replayed into a later one");
    }

    @Test
    void aFailedTurnIsNotCarriedForward(@TempDir Path tempDir) throws Exception {
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        ConversationService conversations = new ConversationService(conversationStore);
        ConversationRecord conversation = conversations.create("user-1", "doomed question");
        Turn failed = conversations.startTurn(conversation.conversationId, "run-failed", "doomed question");
        conversations.finishTurn(conversation.conversationId, failed.turnId(), RunStatus.FAILED, null, "it broke");

        List<ObjectNode> requests = new ArrayList<>();
        service(tempDir, conversationStore, requests, "answer")
                .start("run-2", "next question", "user-1", conversation.conversationId);

        JsonNode input = requests.get(0).get("input");
        assertTrue(input.isTextual(), "a turn that produced no answer leaves nothing to carry");
        assertEquals("next question", input.asText());
    }

    @Test
    void aHistoryOverTheBudgetIsCutDownToTheLastTwoTurns(@TempDir Path tempDir) throws Exception {
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        ConversationService conversations = new ConversationService(conversationStore);
        ConversationRecord conversation = conversations.create("user-1", "oldest question");

        String oldestPrompt = "OLDEST-QUESTION " + repeat("o", 5_000);
        String oldestAnswer = "OLDEST-ANSWER " + repeat("p", 5_000);
        String middlePrompt = "MIDDLE-QUESTION " + repeat("m", 5_000);
        String middleAnswer = "MIDDLE-ANSWER " + repeat("n", 5_000);
        String newestPrompt = "NEWEST-QUESTION " + repeat("x", 5_000);
        String newestAnswer = "NEWEST-ANSWER " + repeat("y", 5_000);
        for (String[] pair : List.of(
                new String[] {oldestPrompt, oldestAnswer},
                new String[] {middlePrompt, middleAnswer},
                new String[] {newestPrompt, newestAnswer}
        )) {
            Turn turn = conversations.startTurn(conversation.conversationId, "run-" + pair[0].substring(0, 6), pair[0]);
            conversations.finishTurn(conversation.conversationId, turn.turnId(), RunStatus.COMPLETED, pair[1], null);
        }

        List<ObjectNode> requests = new ArrayList<>();
        service(tempDir, conversationStore, requests, "answer").start(
                "run-now", "the question now", "user-1", conversation.conversationId);

        String body = requests.get(0).toString();
        JsonNode input = requests.get(0).get("input");
        assertTrue(input.isArray());
        assertEquals("system", input.get(0).path("role").asText(),
                "what was cut down is stated once, at the top");
        assertTrue(input.get(0).path("content").get(0).path("text").asText()
                .startsWith("Earlier in this conversation (1 turn, trimmed to fit):"));
        assertEquals(6, input.size(), "digest, two turns as a question and an answer each, then the prompt");

        assertTrue(body.contains("MIDDLE-QUESTION"), "the second most recent turn stays whole");
        assertTrue(body.contains("NEWEST-ANSWER"), "the most recent turn stays whole");
        assertFalse(body.contains(oldestPrompt),
                "the oldest turn is represented by its digest line, not in full");
        assertFalse(body.contains(TOOL_MARKER));
    }
}
