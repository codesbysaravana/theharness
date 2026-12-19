CREATE TABLE IF NOT EXISTS conversations (
    conversation_id TEXT PRIMARY KEY,
    user_id TEXT,
    title TEXT NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    turns JSONB NOT NULL DEFAULT '[]'::jsonb,
    workspace_key TEXT,
    workspace_rev BIGINT NOT NULL DEFAULT 0,
    workspace_epoch BIGINT NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_conversations_user_updated
    ON conversations (user_id, updated_at DESC, conversation_id ASC);

CREATE INDEX IF NOT EXISTS idx_conversations_updated
    ON conversations (updated_at DESC, conversation_id ASC);

ALTER TABLE runs
    ADD COLUMN IF NOT EXISTS workspace_key TEXT,
    ADD COLUMN IF NOT EXISTS workspace_rev BIGINT NOT NULL DEFAULT 0;
