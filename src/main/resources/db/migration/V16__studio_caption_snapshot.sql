-- Existing quotes lack a frozen prompt and must not be executed.
ALTER TABLE studio_quote ADD COLUMN prompt_snapshot TEXT;
ALTER TABLE studio_job ADD COLUMN started_at TIMESTAMPTZ;
