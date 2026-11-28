CREATE TABLE studio_publication (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL UNIQUE,
    revision_id UUID NOT NULL,
    review_id UUID NOT NULL UNIQUE REFERENCES studio_review(id),
    content_id UUID NOT NULL UNIQUE REFERENCES content(id),
    mode TEXT NOT NULL CHECK (mode IN ('NOW','SCHEDULE','MANUAL')),
    permalink TEXT UNIQUE,
    published_at TIMESTAMPTZ,
    recorded_by TEXT NOT NULL,
    source TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (draft_id,revision_id) REFERENCES studio_draft_revision(draft_id,id),
    CHECK ((mode='MANUAL' AND permalink IS NOT NULL AND published_at IS NOT NULL) OR (mode<>'MANUAL' AND permalink IS NULL AND published_at IS NULL))
);
