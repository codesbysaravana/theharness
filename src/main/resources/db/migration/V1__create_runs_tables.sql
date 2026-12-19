-- ============================================================
-- agenthandler (theharness) Flyway V1 schema
-- Stores run metadata, distributed leases with fencing epochs,
-- and strictly ordered, idempotent run trace events.
-- ============================================================

CREATE TABLE IF NOT EXISTS run_leases (
    run_id TEXT PRIMARY KEY,
    owner_instance TEXT,
    epoch BIGINT NOT NULL DEFAULT 1,
    lease_expires_at BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS runs (
    run_id TEXT PRIMARY KEY,
    user_id TEXT,
    conversation_id TEXT,
    turn_id TEXT,
    status TEXT NOT NULL,
    step INT NOT NULL DEFAULT 0,
    last_response_id TEXT,
    container_id TEXT,
    current_tool_calls JSONB NOT NULL DEFAULT '[]'::jsonb,
    prompt TEXT NOT NULL,
    final_response TEXT,
    error TEXT,
    total_tokens INT NOT NULL DEFAULT 0,
    next_seq BIGINT NOT NULL DEFAULT 1,
    writer_epoch BIGINT NOT NULL DEFAULT 0,
    started_at BIGINT NOT NULL,
    admitted_at BIGINT NOT NULL DEFAULT 0,
    sandbox_ready_at BIGINT NOT NULL DEFAULT 0,
    sandbox_wait_ms BIGINT NOT NULL DEFAULT 0,
    queue_wait_ms BIGINT NOT NULL DEFAULT 0,
    first_model_call_at BIGINT NOT NULL DEFAULT 0,
    first_tool_call_at BIGINT NOT NULL DEFAULT 0,
    last_heartbeat_at BIGINT NOT NULL,
    ended_at BIGINT
);

CREATE INDEX IF NOT EXISTS idx_runs_user_recent
    ON runs (user_id, last_heartbeat_at DESC, started_at DESC, run_id ASC);

CREATE INDEX IF NOT EXISTS idx_runs_recent
    ON runs (last_heartbeat_at DESC, started_at DESC, run_id ASC);

CREATE INDEX IF NOT EXISTS idx_runs_status_heartbeat
    ON runs (status, last_heartbeat_at);

CREATE TABLE IF NOT EXISTS run_events (
    run_id TEXT NOT NULL REFERENCES runs(run_id) ON DELETE CASCADE,
    seq BIGINT NOT NULL,
    event_id TEXT NOT NULL,
    ts BIGINT NOT NULL,
    kind TEXT NOT NULL,
    depth INT NOT NULL,
    label TEXT NOT NULL,
    meta TEXT,
    detail JSONB,
    latency_ms BIGINT,
    tokens_in INT,
    tokens_out INT,
    cost_usd DOUBLE PRECISION,
    status TEXT,
    error TEXT,
    writer_epoch BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (run_id, seq),
    UNIQUE (run_id, event_id)
);
