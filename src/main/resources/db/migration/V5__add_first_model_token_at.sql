-- first token of a run's first model call
ALTER TABLE runs ADD COLUMN IF NOT EXISTS first_model_token_at BIGINT NOT NULL DEFAULT 0;
