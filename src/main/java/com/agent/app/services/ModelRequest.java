package com.agent.app.services;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/**
 * One turn's model call, as the service asks for it: the guidance, the tools, the input this call
 * carries and, on a call that continues an earlier response, the id it continues. How any of that
 * becomes a request on the wire belongs to the provider, not here.
 */
public record ModelRequest(
        String instructions,
        JsonNode tools,
        JsonNode seedInput,
        String previousResponseId,
        JsonNode toolOutputs,
        Deadline deadline,
        BiConsumer<String, String> deltaSink
) {
    /**
     * How long the run may still take. {@code now} is the run's own clock, so the provider and the
     * service agree on when the budget ran out instead of each measuring with its own.
     */
    public record Deadline(long epochMs, long budgetSeconds, LongSupplier now) {

        public boolean passed() {
            return now.getAsLong() >= epochMs;
        }

        public long remainingMs() {
            return Math.max(1L, epochMs - now.getAsLong());
        }

        public String message() {
            return "Run exceeded wall-clock limit (" + budgetSeconds + "s)";
        }
    }
}
