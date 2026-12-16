package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.agent.app.conversations.ConversationRecord;
import com.agent.app.conversations.ConversationService;
import com.agent.app.conversations.FileConversationStore;
import com.agent.app.conversations.Turn;
import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What a conversation buys: the second turn runs in the workspace the first turn built.
 */
class LLMServiceConversationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static JsonNode toolCall(ObjectMapper mapper, int callNumber, String text) throws Exception {
        return mapper.readTree("""
                {
                  "id": "resp_tool_%d",
                  "output": [
                    { "type": "function_call", "call_id": "call_%d", "name": "append_note",
                      "arguments": "{\\"text\\":\\"%s\\"}" }
                  ]
                }
                """.formatted(callNumber, callNumber, text));
    }

    private static JsonNode finalMessage(ObjectMapper mapper, int callNumber) throws Exception {
        return mapper.readTree("""
                {
                  "id": "resp_msg_%d",
                  "output": [
                    { "type": "message", "content": [ { "type": "output_text", "text": "done" } ] }
                  ]
                }
                """.formatted(callNumber));
    }

    @Test
    void aSecondTurnInAConversationFindsTheFilesTheFirstTurnMade(@TempDir Path tempDir) throws Exception {
        Path workspacesRoot = tempDir.resolve("workspaces");
        WorkspaceManager workspaces = new WorkspaceManager(workspacesRoot);
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        ConversationService conversations = new ConversationService(conversationStore);
        ConversationRecord conversation = conversations.create("user-1", "append a note");

        List<Path> seenWorkspaces = new ArrayList<>();
        List<String> toolOutputs = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool(
                "append_note",
                "Appends to note.txt in the workspace and returns the whole file.",
                null,
                (ctx, args) -> {
                    try {
                        seenWorkspaces.add(ctx.workspace());
                        Path note = ctx.workspace().resolve("note.txt");
                        String existing = Files.exists(note) ? Files.readString(note) : "";
                        String appended = existing + args.path("text").asText();
                        Files.writeString(note, appended);
                        toolOutputs.add(appended);
                        return appended;
                    } catch (Exception e) {
                        return "Tool error: " + e.getMessage();
                    }
                }
        ));

        LLMService service = new LLMService(
                null,
                "test-key",
                registry,
                new FileRunStore(tempDir.resolve("runs")),
                new RunEventBus(),
                workspaces,
                null,
                conversationStore
        ) {
            int calls = 0;

            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                calls++;
                return switch (calls) {
                    case 1 -> toolCall(mapper, 1, "one");
                    case 2 -> finalMessage(mapper, 2);
                    case 3 -> toolCall(mapper, 3, "two");
                    default -> finalMessage(mapper, 4);
                };
            }
        };

        RunResult firstTurn = service.start("run-turn-1", "append a note", "user-1", conversation.conversationId);
        RunResult secondTurn = service.start("run-turn-2", "append a note", "user-1", conversation.conversationId);

        assertEquals("done", firstTurn.response());
        assertEquals("done", secondTurn.response());
        assertEquals(2, seenWorkspaces.size());
        assertEquals(seenWorkspaces.get(0), seenWorkspaces.get(1),
                "both turns must run in one workspace, and it must be the conversation's");
        assertEquals(workspaces.workspaceForConversation(conversation.conversationId), seenWorkspaces.get(0));
        assertEquals(List.of("one", "onetwo"), toolOutputs,
                "the second turn must see the file the first turn left behind");

        ConversationRecord reloaded = conversations.require(conversation.conversationId, "user-1");
        assertEquals(2, reloaded.turns.size());
        assertEquals(List.of("run-turn-1", "run-turn-2"), reloaded.turns.stream().map(Turn::runId).toList());
        assertEquals(RunStatus.COMPLETED, reloaded.turns.get(0).status());
        assertEquals("done", reloaded.turns.get(1).response());

        RunRecord storedRun = new FileRunStore(tempDir.resolve("runs")).load("run-turn-2").orElseThrow();
        assertEquals(conversation.conversationId, storedRun.conversationId,
                "the conversation id has to survive a save, not just live in memory");
        assertEquals(reloaded.turns.get(1).turnId(), storedRun.turnId);
    }

    @Test
    void aRunWithNoConversationGetsOneOfItsOwn(@TempDir Path tempDir) throws Exception {
        FileConversationStore conversationStore = new FileConversationStore(tempDir.resolve("conversations"));
        LLMService service = new LLMService(
                null,
                "test-key",
                new ToolRegistry(),
                new FileRunStore(tempDir.resolve("runs")),
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                null,
                conversationStore
        ) {
            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                return finalMessage(mapper, 1);
            }
        };

        service.start("run-loose", "hello there", "user-1");

        List<ConversationRecord> all = conversationStore.listAll();
        assertEquals(1, all.size());
        assertEquals("hello there", all.get(0).title);
        assertEquals(1, all.get(0).turns.size());
        assertEquals("run-loose", all.get(0).turns.get(0).runId());
        assertEquals(RunStatus.COMPLETED, all.get(0).turns.get(0).status());
    }

    @Test
    void startingInAConversationThatIsNotThereWritesNoRun(@TempDir Path tempDir) throws Exception {
        LLMService service = new LLMService(
                null,
                "test-key",
                new ToolRegistry(),
                new FileRunStore(tempDir.resolve("runs")),
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                null,
                new FileConversationStore(tempDir.resolve("conversations"))
        );

        assertThrows(NoSuchElementException.class,
                () -> service.start("run-orphan", "hello", "user-1", "no-such-conversation"));
        assertFalse(service.runExists("run-orphan"),
                "a run must not be created for a conversation that does not exist");
    }
}
