ALTER TABLE studio_draft_revision
    ADD COLUMN final_video_asset_id UUID REFERENCES studio_asset(id),
    ADD COLUMN export_asset_id UUID REFERENCES studio_asset(id),
    ADD COLUMN export_status TEXT NOT NULL DEFAULT 'NONE' CHECK (export_status IN ('NONE','READY','STALE')),
    ADD CONSTRAINT studio_ready_export_asset CHECK (export_status <> 'READY' OR export_asset_id IS NOT NULL);
