package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunRecord.TraceEvent;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class RunRecordTest {

    private static RunRecord populated() throws Exception {
        RunRecord source = new RunRecord("run-copy", "a prompt");
        for (Field field : RunRecord.class.getFields()) {
            Class<?> type = field.getType();
            if (type == String.class) {
                field.set(source, "value-of-" + field.getName());
            } else if (type == int.class) {
                field.setInt(source, 7);
            } else if (type == long.class) {
                field.setLong(source, 11L);
            } else if (type == Long.class) {
                field.set(source, 13L);
            } else if (type == RunStatus.class) {
                field.set(source, RunStatus.RUNNING);
            } else if (List.class.isAssignableFrom(type)) {
                if ("events".equals(field.getName())) {
                    field.set(source, new ArrayList<>(List.of(
                            new TraceEvent("ev-1", "step", 0, "step 1", null, null, null, null, null, null, null, null))));
                } else {
                    field.set(source, new ArrayList<>(List.of(
                            new ToolCall("call-1", "run_command", "{}", ToolCallStatus.RUNNING, null))));
                }
            }
        }
        return source;
    }

    @Test
    void copyCarriesEveryField() throws Exception {
        RunRecord source = populated();
        RunRecord copy = source.copy();

        for (Field field : RunRecord.class.getFields()) {
            Object expected = field.get(source);
            Object actual = field.get(copy);
            assertEquals(expected, actual, "field " + field.getName() + " must be copied");
            if (List.class.isAssignableFrom(field.getType())) {
                assertNotSame(expected, actual, "field " + field.getName() + " must be a new list");
            }
        }
    }

    @Test
    void copyWithoutEventsKeepsEverythingElse() throws Exception {
        RunRecord source = populated();
        RunRecord metadata = source.copyWithoutEvents();

        assertTrue(metadata.events.isEmpty(), "the state snapshot keeps no event payloads");
        for (Field field : RunRecord.class.getFields()) {
            if ("events".equals(field.getName())) {
                continue;
            }
            assertEquals(field.get(source), field.get(metadata), "field " + field.getName() + " must be copied");
        }
    }
}
