ALTER TABLE studio_job ALTER COLUMN quote_id DROP NOT NULL;
CREATE TABLE studio_export_job (
    job_id UUID PRIMARY KEY REFERENCES studio_job(id),
    draft_id UUID NOT NULL,
    revision_id UUID NOT NULL,
    format TEXT NOT NULL CHECK (format = 'MP4_9_16'),
    FOREIGN KEY (draft_id,revision_id) REFERENCES studio_draft_revision(draft_id,id)
);
