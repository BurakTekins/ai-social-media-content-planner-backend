CREATE TABLE studio_review (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL,
    revision_id UUID NOT NULL,
    token_hash CHAR(64) NOT NULL UNIQUE,
    account_identifier TEXT NOT NULL,
    caption_hash CHAR(64) NOT NULL,
    asset_id UUID REFERENCES studio_asset(id),
    asset_hash CHAR(64),
    decision TEXT NOT NULL DEFAULT 'PENDING' CHECK (decision IN ('PENDING','APPROVED','CHANGES_REQUESTED')),
    note TEXT,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (draft_id, revision_id) REFERENCES studio_draft_revision(draft_id, id),
    CHECK ((asset_id IS NULL AND asset_hash IS NULL) OR (asset_id IS NOT NULL AND asset_hash IS NOT NULL))
);
CREATE UNIQUE INDEX studio_review_one_active_per_draft ON studio_review(draft_id) WHERE revoked_at IS NULL;
