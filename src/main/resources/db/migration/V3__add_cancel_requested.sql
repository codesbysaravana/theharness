ALTER TABLE runs
    ADD COLUMN IF NOT EXISTS cancel_requested_at BIGINT;
