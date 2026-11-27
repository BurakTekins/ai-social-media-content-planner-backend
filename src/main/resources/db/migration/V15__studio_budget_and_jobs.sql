-- Money is stored in millionths of USD. A reservation is never presented as observed spend.
CREATE TABLE studio_budget (
    brand_key TEXT PRIMARY KEY,
    limit_micros BIGINT NOT NULL CHECK (limit_micros >= 0),
    reserved_micros BIGINT NOT NULL DEFAULT 0 CHECK (reserved_micros >= 0),
    spent_micros BIGINT NOT NULL DEFAULT 0 CHECK (spent_micros >= 0)
);
CREATE TABLE studio_quote (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL,
    revision_id UUID NOT NULL,
    brand_key TEXT NOT NULL REFERENCES studio_budget(brand_key),
    step TEXT NOT NULL CHECK (step IN ('CAPTION','IMAGE','STORYBOARD','KEYFRAME','CLIP')),
    input JSONB NOT NULL CHECK (jsonb_typeof(input) = 'object'),
    provider TEXT NOT NULL,
    model TEXT NOT NULL,
    amount_micros BIGINT NOT NULL CHECK (amount_micros >= 0),
    price_version TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    FOREIGN KEY (draft_id, revision_id) REFERENCES studio_draft_revision(draft_id, id)
);
CREATE TABLE studio_job (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL REFERENCES studio_draft(id),
    quote_id UUID NOT NULL UNIQUE REFERENCES studio_quote(id),
    state TEXT NOT NULL CHECK (state IN ('QUEUED','RUNNING','SUCCEEDED','FAILED','REVIEW_REQUIRED')),
    reserved_micros BIGINT NOT NULL CHECK (reserved_micros >= 0),
    result_revision_id UUID,
    error_code TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (draft_id, result_revision_id) REFERENCES studio_draft_revision(draft_id, id)
);
