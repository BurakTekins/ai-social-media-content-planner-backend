ALTER TABLE studio_provider_evidence ADD COLUMN file_id TEXT;
ALTER TABLE studio_provider_evidence ADD COLUMN download_attempted_at TIMESTAMPTZ;
ALTER TABLE studio_publication ADD COLUMN verified_media_id TEXT;
CREATE UNIQUE INDEX studio_publication_verified_media_id ON studio_publication(verified_media_id) WHERE verified_media_id IS NOT NULL;
ALTER TABLE studio_metric_poll ADD COLUMN search_cursor TEXT CHECK (search_cursor IS NULL OR length(search_cursor) <= 512);
