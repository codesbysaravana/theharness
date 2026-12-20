package com.agent.app.telemetry;

import java.util.Map;

/**
 * Dollars per million tokens, per model. A model that is not here gets no cost figure at all:
 * pricing a run at some other model's rate is a number that means nothing, and a span attribute
 * that is wrong is worse than one that is missing.
 *
 * <p>This is the same table, and the same rule, as {@code web/src/lib/rates.ts}. Adding a model
 * means adding its published price to both, not guessing one.
 */
public final class ModelRates {

    private record Rate(double in, double out) {}

    private static final Map<String, Rate> RATES = Map.of(
            "gpt-4o-mini", new Rate(0.15, 0.6)
    );

    private ModelRates() {
    }

    /** The cost of these tokens on this model, or null when the model has no published rate here. */
    public static Double costOf(String model, long tokensIn, long tokensOut) {
        if (model == null) {
            return null;
        }
        Rate rate = RATES.get(model);
        if (rate == null) {
            return null;
        }
        return (tokensIn / 1_000_000.0) * rate.in + (tokensOut / 1_000_000.0) * rate.out;
    }
}
