package com.agent.app.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.conversations.FileConversationStore;
import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.services.CannedModelProvider;
import com.agent.app.services.LLMService;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The spans a run produces, asserted against a real SDK and an in-memory exporter rather than a
 * mock: the point of the instrumentation is the shape of the trace, so the test reads the trace.
 */
class TelemetryTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private InMemorySpanExporter exporter;

    @BeforeEach
    void installSdk() {
        exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        GlobalOpenTelemetry.resetForTest();
        GlobalOpenTelemetry.set(OpenTelemetrySdk.builder().setTracerProvider(provider).build());
    }

    @AfterEach
    void removeSdk() {
        GlobalOpenTelemetry.resetForTest();
    }

    @Test
    void aRunIsOneTraceWithItsModelCallsAndToolCallsUnderIt(@TempDir Path tempDir) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool(
                "append_note",
                "Pretends to append a note.",
                null,
                (ctx, args) -> "appended"
        ));

        AtomicInteger calls = new AtomicInteger();
        LLMService service = new LLMService(
                registry,
                new FileRunStore(tempDir.resolve("runs")),
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                null,
                new FileConversationStore(tempDir.resolve("conversations")),
                new CannedModelProvider("gpt-4o-mini", null, body -> switch (calls.incrementAndGet()) {
                    case 1 -> toolCall(1);
                    default -> finalMessage(2);
                })
        );

        service.start("run-trace-1", "append a note", "user-1");

        List<SpanData> spans = exporter.getFinishedSpanItems();
        SpanData run = only(spans, "run");
        SpanData firstModel = nth(spans, "model.call", 0);
        SpanData tool = only(spans, "tool.call");

        // One trace: every span in a run shares the run's trace id, so the timeline opens from it.
        assertEquals(run.getTraceId(), firstModel.getTraceId());
        assertEquals(run.getTraceId(), tool.getTraceId());
        assertEquals(run.getSpanId(), firstModel.getParentSpanId());
        assertEquals(run.getSpanId(), tool.getParentSpanId());

        // Findable from a run id, and carrying what the run was.
        assertEquals("run-trace-1", run.getAttributes().get(Telemetry.RUN_ID));
        assertEquals("gpt-4o-mini", run.getAttributes().get(Telemetry.MODEL));
        assertEquals("user-1", run.getAttributes().get(Telemetry.USER_ID));
        assertNotNull(run.getAttributes().get(Telemetry.CONVERSATION_ID));
        assertEquals("COMPLETED", run.getAttributes().get(Telemetry.RUN_STATUS));

        // Tokens and cost, from the two replies the run made.
        assertEquals(20L, run.getAttributes().get(Telemetry.TOKENS_IN));
        assertEquals(10L, run.getAttributes().get(Telemetry.TOKENS_OUT));
        double cost = run.getAttributes().get(Telemetry.COST_USD);
        assertTrue(cost > 0.0 && cost < 0.001, "cost should be priced from the rate table: " + cost);

        // The model call carries the model and its own tokens; the tool call names the tool.
        assertEquals("gpt-4o-mini", firstModel.getAttributes().get(Telemetry.MODEL));
        assertEquals(10L, firstModel.getAttributes().get(Telemetry.TOKENS_IN));
        assertEquals("append_note", tool.getAttributes().get(Telemetry.TOOL_NAME));
        assertEquals(Boolean.FALSE, tool.getAttributes().get(Telemetry.TOOL_FAILED));
    }

    @Test
    void withoutAnSdkEverySpanIsANoOpAndNothingIsRecorded() {
        GlobalOpenTelemetry.resetForTest();
        assertFalse(Telemetry.enabled());

        Span span = Telemetry.start("run", null);
        assertFalse(span.isRecording());
        span.setAttribute(Telemetry.RUN_ID, "run-nothing");
        span.end();

        assertTrue(exporter.getFinishedSpanItems().isEmpty());
    }

    private static SpanData only(List<SpanData> spans, String name) {
        return nth(spans, name, 0);
    }

    private static SpanData nth(List<SpanData> spans, String name, int index) {
        List<SpanData> matching = spans.stream().filter(s -> s.getName().equals(name)).toList();
        assertTrue(matching.size() > index, "no span named " + name + " at " + index + " in " + names(spans));
        return matching.get(index);
    }

    private static List<String> names(List<SpanData> spans) {
        return spans.stream().map(SpanData::getName).toList();
    }

    private JsonNode toolCall(int callNumber) throws Exception {
        return mapper.readTree("""
                {
                  "id": "resp_tool_%d",
                  "usage": { "input_tokens": 10, "output_tokens": 5 },
                  "output": [
                    { "type": "function_call", "call_id": "call_%d", "name": "append_note",
                      "arguments": "{\\"text\\":\\"one\\"}" }
                  ]
                }
                """.formatted(callNumber, callNumber));
    }

    private JsonNode finalMessage(int callNumber) throws Exception {
        return mapper.readTree("""
                {
                  "id": "resp_msg_%d",
                  "usage": { "input_tokens": 10, "output_tokens": 5 },
                  "output": [
                    { "type": "message", "content": [ { "type": "output_text", "text": "done" } ] }
                  ]
                }
                """.formatted(callNumber));
    }
}
