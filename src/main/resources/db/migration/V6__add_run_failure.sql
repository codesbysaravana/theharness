-- The exception that ended a run: its class, its message and its frames, kept on the run itself.
-- A run that fails used to leave one sentence in `error` and everything else in the process log,
-- which is gone the moment the pod restarts. This is the column the errors view reads back.
ALTER TABLE runs ADD COLUMN IF NOT EXISTS failure JSONB;
