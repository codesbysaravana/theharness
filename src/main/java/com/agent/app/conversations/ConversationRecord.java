package com.agent.app.conversations;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A durable conversation: the thing a person comes back to. A run is one execution of one turn
 * inside it, and the workspace directory belongs to the conversation, so a later turn sees the
 * files an earlier turn made.
 *
 * The workspace path is not stored here. It is derived from the conversation id and the configured
 * workspace root, so moving {@code SANDBOX_WORKSPACE_DIR} cannot leave a conversation pointing at a
 * directory that no longer exists.
 */
public class ConversationRecord {

    private static final Pattern SAFE_CONVERSATION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");

    public static final int MAX_TITLE_LENGTH = 80;

    public String conversationId;
    public String userId;
    public String title;
    public long createdAt;
    public long updatedAt;
    public List<Turn> turns = new ArrayList<>();

    public ConversationRecord() {}

    public ConversationRecord(String conversationId, String userId, String title, long createdAt) {
        this.conversationId = validateConversationId(conversationId);
        this.userId = userId;
        this.title = titleFor(title);
        this.createdAt = createdAt;
        this.updatedAt = createdAt;
    }

    public static String validateConversationId(String conversationId) {
        if (conversationId == null || !SAFE_CONVERSATION_ID.matcher(conversationId).matches()) {
            throw new IllegalArgumentException("Invalid conversationId: " + conversationId);
        }
        return conversationId;
    }

    /**
     * A conversation's title is the first line of the message that started it, trimmed to something
     * that fits in a list.
     */
    public static String titleFor(String text) {
        if (text == null) {
            return "";
        }
        String line = text.strip();
        int newline = line.indexOf('\n');
        if (newline >= 0) {
            line = line.substring(0, newline).strip();
        }
        if (line.length() > MAX_TITLE_LENGTH) {
            line = line.substring(0, MAX_TITLE_LENGTH).strip();
        }
        return line;
    }

    /** The turns in the order they were asked, which is the order they are stored in. */
    public List<String> turnIds() {
        List<String> ids = new ArrayList<>();
        if (turns == null) {
            return ids;
        }
        for (Turn turn : turns) {
            ids.add(turn.turnId());
        }
        return ids;
    }

    public Turn turn(String turnId) {
        if (turns == null) {
            return null;
        }
        for (Turn turn : turns) {
            if (turn.turnId().equals(turnId)) {
                return turn;
            }
        }
        return null;
    }

    public Turn turnForRun(String runId) {
        if (turns == null || runId == null) {
            return null;
        }
        for (Turn turn : turns) {
            if (runId.equals(turn.runId())) {
                return turn;
            }
        }
        return null;
    }
}
