package com.agent.app.conversations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Keeps the history a new turn carries from growing without bound.
 *
 * Under the budget, every earlier turn goes in whole. Over it, the last two turns stay verbatim and
 * the turns before them are cut down to one line each, newest first, until what is left of the budget
 * is used. A line that does not fit is dropped rather than truncated into nonsense, and the digest
 * says how many turns it dropped so the model knows the conversation is older than what it can see.
 *
 * The summary is built here rather than by another model call. A model-written summary would cost a
 * request and add a failure mode to the path that runs before a turn's first token; a bounded digest
 * caps the context just as well, and it is the same on every run, which makes it testable.
 */
public final class ConversationCompactor {

    public static final int DEFAULT_TOKEN_BUDGET = 6_000;

    private static final int CHARS_PER_TOKEN = 4;
    private static final int VERBATIM_TAIL_TURNS = 2;
    private static final int SUMMARY_LINE_CHARS = 200;
    private static final int TURN_OVERHEAD_TOKENS = 4;

    /** Turns to send whole, plus the digest of the ones that did not fit. */
    public record Compaction(List<Turn> verbatimTurns, String summary, int droppedTurns) {
        public boolean compacted() {
            return summary != null;
        }
    }

    private final int tokenBudget;

    public ConversationCompactor(int tokenBudget) {
        if (tokenBudget < 1) {
            throw new IllegalArgumentException("tokenBudget must be at least 1, got: " + tokenBudget);
        }
        this.tokenBudget = tokenBudget;
    }

    public int tokenBudget() {
        return tokenBudget;
    }

    public Compaction compact(List<Turn> turns) {
        if (turns == null || turns.isEmpty()) {
            return new Compaction(List.of(), null, 0);
        }
        if (estimateTokens(turns) <= tokenBudget) {
            return new Compaction(List.copyOf(turns), null, 0);
        }
        int tailStart = Math.max(0, turns.size() - VERBATIM_TAIL_TURNS);
        List<Turn> tail = List.copyOf(turns.subList(tailStart, turns.size()));
        List<Turn> older = turns.subList(0, tailStart);
        if (older.isEmpty()) {
            // The two most recent turns alone are over budget. They still go whole: the most recent
            // thing that was said is the thing the next turn is answering.
            return new Compaction(tail, null, 0);
        }
        String summary = summarise(older, tokenBudget - estimateTokens(tail));
        return new Compaction(tail, summary, older.size());
    }

    /**
     * A rough English estimate. Four characters to a token is close enough to decide what to drop, and
     * it keeps a tokenizer out of the dependency list.
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (text.length() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
    }

    static int estimateTokens(List<Turn> turns) {
        int total = 0;
        for (Turn turn : turns) {
            total += estimateTokens(turn.prompt()) + estimateTokens(turn.response()) + TURN_OVERHEAD_TOKENS;
        }
        return total;
    }

    private static String summarise(List<Turn> older, int remainingTokens) {
        if (older.isEmpty() || remainingTokens <= 0) {
            return null;
        }
        String header = "Earlier in this conversation (" + older.size()
                + (older.size() == 1 ? " turn" : " turns") + ", trimmed to fit):";
        int used = estimateTokens(header);
        List<String> lines = new ArrayList<>();
        for (int i = older.size() - 1; i >= 0; i--) {
            Turn turn = older.get(i);
            String line = "- user: " + oneLine(turn.prompt()) + "\n  assistant: " + oneLine(turn.response());
            int cost = estimateTokens(line);
            if (used + cost > remainingTokens) {
                break;
            }
            lines.add(line);
            used += cost;
        }
        if (lines.isEmpty()) {
            return null;
        }
        Collections.reverse(lines);
        StringBuilder summary = new StringBuilder(header);
        for (String line : lines) {
            summary.append('\n').append(line);
        }
        int dropped = older.size() - lines.size();
        if (dropped > 0) {
            summary.append("\n... ").append(dropped)
                    .append(dropped == 1 ? " earlier turn dropped." : " earlier turns dropped.");
        }
        return summary.toString();
    }

    private static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String single = text.replaceAll("\\s+", " ").strip();
        if (single.length() <= SUMMARY_LINE_CHARS) {
            return single;
        }
        return single.substring(0, SUMMARY_LINE_CHARS) + "...";
    }
}
