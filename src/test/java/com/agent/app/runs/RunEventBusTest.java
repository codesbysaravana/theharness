package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class RunEventBusTest {

    @Test
    void deliversSnapshotsToSubscribersOfThatRunOnly() {
        RunEventBus bus = new RunEventBus();
        List<String> seen = new ArrayList<>();

        AutoCloseable subscription = bus.subscribe("run-1", record -> seen.add(record.finalResponse));
        bus.subscribe("run-2", record -> seen.add("wrong run"));

        bus.publish(record("run-1", "first"));
        bus.publish(record("run-1", "second"));
        bus.publish(record("run-3", "nobody is listening"));

        assertEquals(List.of("first", "second"), seen);
        assertDoesNotThrow(subscription::close);
    }

    @Test
    void closingASubscriptionRemovesItFromTheCount() throws Exception {
        RunEventBus bus = new RunEventBus();
        assertEquals(0, bus.subscriberCount("run-1"));

        AutoCloseable first = bus.subscribe("run-1", record -> {});
        AutoCloseable second = bus.subscribe("run-1", record -> {});
        assertEquals(2, bus.subscriberCount("run-1"));

        first.close();
        assertEquals(1, bus.subscriberCount("run-1"));

        second.close();
        assertEquals(0, bus.subscriberCount("run-1"));

        // Closing twice must not throw or corrupt the count.
        assertDoesNotThrow(first::close);
        assertEquals(0, bus.subscriberCount("run-1"));
    }

    @Test
    void aFailingSubscriberDoesNotStopTheRunOrTheOtherSubscribers() {
        RunEventBus bus = new RunEventBus();
        List<String> seen = new ArrayList<>();

        bus.subscribe("run-1", record -> {
            throw new IllegalStateException("listener died");
        });
        bus.subscribe("run-1", record -> seen.add("still delivered"));

        assertDoesNotThrow(() -> bus.publish(record("run-1", "payload")));
        assertEquals(List.of("still delivered"), seen);
    }

    private static RunRecord record(String runId, String finalResponse) {
        RunRecord record = new RunRecord(runId, "prompt");
        record.finalResponse = finalResponse;
        return record;
    }
}
