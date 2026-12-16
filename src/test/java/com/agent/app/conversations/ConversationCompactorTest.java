package com.agent.app.conversations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.RunStatus;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class ConversationCompactorTest {

    private static Turn turn(int index, String prompt, String response) {
        return new Turn(
                "turn-" + index,
                "conv-1",
                "run-" + index,
                prompt,
                RunStatus.COMPLETED,
                response,
                null,
                index,
                (long) index
        );
    }

    private static String repeat(String unit, int length) {
        StringBuilder sb = new StringBuilder(length + unit.length());
        while (sb.length() < length) {
            sb.append(unit);
        }
        return sb.substring(0, length);
    }

    @Test
    void aHistoryInsideTheBudgetIsLeftAlone() {
        List<Turn> turns = List.of(turn(1, "one", "first answer"), turn(2, "two", "second answer"));

        ConversationCompactor.Compaction compaction = new ConversationCompactor(6_000).compact(turns);

        assertEquals(2, compaction.verbatimTurns().size());
        assertNull(compaction.summary(), "nothing to trim, so nothing is trimmed");
        assertEquals(0, compaction.droppedTurns());
        assertFalse(compaction.compacted());
    }

    @Test
    void anEmptyHistoryCompactsToNothing() {
        ConversationCompactor.Compaction compaction = new ConversationCompactor(100).compact(List.of());

        assertTrue(compaction.verbatimTurns().isEmpty());
        assertNull(compaction.summary());
    }

    @Test
    void overTheBudgetTheLastTwoTurnsStayWholeAndTheRestBecomeADigest() {
        String oldest = "OLDEST " + repeat("a", 4_000);
        String oldestAnswer = "OLDEST ANSWER " + repeat("b", 4_000);
        List<Turn> turns = List.of(
                turn(1, oldest, oldestAnswer),
                turn(2, "middle question", "middle answer"),
                turn(3, "newest question", "newest answer")
        );

        ConversationCompactor.Compaction compaction = new ConversationCompactor(1_200).compact(turns);

        assertTrue(compaction.compacted());
        assertEquals(List.of("turn-2", "turn-3"),
                compaction.verbatimTurns().stream().map(Turn::turnId).toList());
        assertEquals(1, compaction.droppedTurns());
        assertTrue(compaction.summary().startsWith("Earlier in this conversation (1 turn, trimmed to fit):"));
        assertTrue(compaction.summary().contains("OLDEST"));
        assertFalse(compaction.summary().contains(oldest),
                "the digest carries a cut-down line, not the whole turn");
    }

    @Test
    void theLastTwoTurnsStayWholeEvenWhenTheyAloneAreOverBudget() {
        List<Turn> turns = List.of(
                turn(1, "old question", "old answer"),
                turn(2, "big question " + repeat("c", 9_000), "big answer " + repeat("d", 9_000))
        );

        ConversationCompactor.Compaction compaction = new ConversationCompactor(500).compact(turns);

        assertEquals(2, compaction.verbatimTurns().size(),
                "the most recent thing said is what the next turn is answering");
        assertNull(compaction.summary(), "no budget left for a digest, so there is no digest");
    }

    @Test
    void theDigestDropsTheOldestLinesWhenTheBudgetRunsOut() {
        List<Turn> older = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            older.add(turn(i, "question " + i + " " + repeat("q", 300), "answer " + i + " " + repeat("r", 300)));
        }
        List<Turn> turns = new ArrayList<>(older);
        turns.add(turn(7, "a", "b"));
        turns.add(turn(8, "c", "d"));

        ConversationCompactor.Compaction compaction = new ConversationCompactor(260).compact(turns);

        assertTrue(compaction.compacted());
        assertEquals(6, compaction.droppedTurns());
        assertTrue(compaction.summary().contains("earlier turns dropped"),
                "a digest that leaves turns out has to say how many: " + compaction.summary());
        assertTrue(compaction.summary().contains("question 6"),
                "the newest of the older turns is the one worth keeping");
        assertFalse(compaction.summary().contains("question 1 "),
                "the oldest line is the first to go");
    }

    @Test
    void estimatesFourCharactersToAToken() {
        assertEquals(0, ConversationCompactor.estimateTokens(""));
        assertEquals(0, ConversationCompactor.estimateTokens((String) null));
        assertEquals(1, ConversationCompactor.estimateTokens("abc"));
        assertEquals(1, ConversationCompactor.estimateTokens("abcd"));
        assertEquals(2, ConversationCompactor.estimateTokens("abcde"));
    }

    @Test
    void rejectsABudgetThatCannotHoldAnything() {
        assertThrows(IllegalArgumentException.class, () -> new ConversationCompactor(0));
        assertThrows(IllegalArgumentException.class, () -> new ConversationCompactor(-1));
    }
}
