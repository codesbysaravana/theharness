ALTER TABLE runs
    ADD COLUMN IF NOT EXISTS next_rev BIGINT NOT NULL DEFAULT 1;

ALTER TABLE run_events
    ADD COLUMN IF NOT EXISTS rev BIGINT NOT NULL DEFAULT 0;

UPDATE run_events
SET rev = seq
WHERE rev = 0;

UPDATE runs
SET next_rev = GREATEST(next_rev, next_seq);

CREATE INDEX IF NOT EXISTS idx_run_events_rev
    ON run_events (run_id, rev ASC);
