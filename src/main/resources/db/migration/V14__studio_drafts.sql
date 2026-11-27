-- Studio records are separate from legacy content until a reviewed revision is published.
CREATE TABLE studio_asset (
    id UUID PRIMARY KEY,
    mime_type VARCHAR(255) NOT NULL,
    original_filename TEXT NOT NULL,
    content BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT studio_asset_size_check CHECK (octet_length(content) BETWEEN 1 AND 20971520)
);

CREATE TABLE studio_draft (
    id UUID PRIMARY KEY,
    current_revision_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE studio_draft_revision (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL REFERENCES studio_draft(id),
    brief TEXT NOT NULL,
    sources JSONB NOT NULL,
    caption TEXT NOT NULL,
    overlay JSONB NOT NULL,
    image_asset_id UUID REFERENCES studio_asset(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (draft_id, id),
    CONSTRAINT studio_sources_array_check CHECK (jsonb_typeof(sources) = 'array' AND jsonb_array_length(sources) <= 10),
    CONSTRAINT studio_overlay_object_check CHECK (jsonb_typeof(overlay) = 'object')
);

ALTER TABLE studio_draft ADD CONSTRAINT studio_draft_current_revision_fk
    FOREIGN KEY (id, current_revision_id) REFERENCES studio_draft_revision(draft_id, id)
    DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE studio_idempotency (
    principal TEXT NOT NULL,
    operation TEXT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    response_status INTEGER NOT NULL,
    response_body JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (principal, operation, idempotency_key),
    CONSTRAINT studio_idempotency_key_length CHECK (length(idempotency_key) BETWEEN 8 AND 128)
);
