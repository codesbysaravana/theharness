package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.services.StubModelProvider.Settings;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The stub provider exists so a load test can measure this service with the model provider taken
 * out of it: no network, a fixed wait, a fixed token count. It holds no HTTP client, which is what
 * makes "no network" true by construction rather than by assertion.
 */
class StubModelProviderTest {

    @Test
    void answersFromMemoryWithoutTouchingTheNetwork(@TempDir Path dir) throws Exception {
        List<Long> sleeps = new ArrayList<>();
        LLMService service = stubService(dir, sleeps, new Settings(250L, 1000, 50));

        RunResult result = service.start("run-stub", "hello");

        assertEquals(StubModelProvider.RESPONSE_TEXT, result.response());
        assertEquals(List.of(250L), sleeps, "the configured delay is the only wait in the run");
        RunRecord stored = new FileRunStore(dir).load("run-stub").orElseThrow();
        assertEquals(RunStatus.COMPLETED, stored.status);
        assertEquals(1050, stored.totalTokens);
    }

    @Test
    void theStubbedReplyHasTheShapeTheRealApiReturns() throws Exception {
        StubModelProvider provider = new StubModelProvider(new Settings(0L, 1000, 50), millis -> {});

        JsonNode first = provider.responseJson(null);
        JsonNode second = provider.responseJson(null);

        assertEquals("response", first.path("object").asText());
        assertEquals("completed", first.path("status").asText());
        assertEquals("message", first.path("output").path(0).path("type").asText());
        assertEquals(
                StubModelProvider.RESPONSE_TEXT,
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
    }

    @Test
    void theStubbedReplyReadsBackAsTheSameAnswerTheRealProviderWouldGive() throws Exception {
        StubModelProvider provider = new StubModelProvider(new Settings(0L, 1000, 50), millis -> {});

        ModelReply reply = provider.call(new ModelRequest("instructions", null, null, null, null, null, null));

        assertEquals(StubModelProvider.RESPONSE_TEXT, reply.outputText());
        assertEquals(1000, reply.inputTokens());
        assertEquals(50, reply.outputTokens());
        assertTrue(reply.toolCalls().isEmpty(), "the stub asks for no tools");
        assertTrue(reply.responseId().startsWith("resp_stub_"));
    }

    @Test
    void refusesSettingsThatWouldMakeALoadTestLie() {
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new Settings(-1L, 1000, 50)
        );
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> new Settings(0L, 0, 50)
        );
    }

    private LLMService stubService(Path dir, List<Long> sleeps, Settings settings) {
        return new LLMService(
                new ToolRegistry(),
                new FileRunStore(dir),
                4,
                new StubModelProvider(settings, sleeps::add)
        );
    }

    @Test
    void asksForOneRunCommandOnTheFirstStepWhenItIsGivenOne() throws Exception {
        StubModelProvider provider = new StubModelProvider(
                new Settings(0L, 1000, 50, "ls -la /workspace"), millis -> {});

        ModelReply first = provider.call(new ModelRequest(null, null, null, null, null, null, null));
        assertEquals(1, first.toolCalls().size(), "one tool call on the first step");
        assertEquals("run_command", first.toolCalls().get(0).name());
        assertTrue(first.toolCalls().get(0).arguments().contains("ls -la /workspace"),
                first.toolCalls().get(0).arguments());
        assertNull(first.outputText(), "a tool call is not also an answer");

        ModelReply second = provider.call(
                new ModelRequest(null, null, null, first.responseId(), null, null, null));
        assertTrue(second.toolCalls().isEmpty(), "the step after the tool result is the answer");
        assertEquals(StubModelProvider.RESPONSE_TEXT, second.outputText());
    }

    @Test
    void aStubWithNoCommandNeverCallsATool() throws Exception {
        StubModelProvider provider = new StubModelProvider(new Settings(0L, 1000, 50), millis -> {});

        ModelReply reply = provider.call(new ModelRequest(null, null, null, null, null, null, null));

        assertTrue(reply.toolCalls().isEmpty());
        assertEquals(StubModelProvider.RESPONSE_TEXT, reply.outputText());
    }
}
