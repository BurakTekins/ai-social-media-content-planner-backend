CREATE TABLE studio_scene (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL REFERENCES studio_draft(id),
    UNIQUE(draft_id,id)
);
CREATE TABLE studio_scene_revision (
    id UUID PRIMARY KEY,
    scene_id UUID NOT NULL REFERENCES studio_scene(id),
    description TEXT NOT NULL,
    duration_seconds INTEGER NOT NULL CHECK (duration_seconds BETWEEN 1 AND 60),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(scene_id,id)
);
CREATE TABLE studio_scene_frame (
    id UUID PRIMARY KEY,
    scene_revision_id UUID NOT NULL REFERENCES studio_scene_revision(id),
    asset_id UUID NOT NULL REFERENCES studio_asset(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(scene_revision_id,id)
);
CREATE TABLE studio_frame_approval (
    id UUID PRIMARY KEY,
    scene_revision_id UUID NOT NULL,
    frame_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY(scene_revision_id,frame_id) REFERENCES studio_scene_frame(scene_revision_id,id),
    UNIQUE(scene_revision_id,frame_id),
    UNIQUE(scene_revision_id,frame_id,id)
);
CREATE TABLE studio_scene_clip (
    id UUID PRIMARY KEY,
    scene_revision_id UUID NOT NULL,
    frame_id UUID NOT NULL,
    approval_id UUID NOT NULL,
    asset_id UUID NOT NULL REFERENCES studio_asset(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY(scene_revision_id,frame_id,approval_id) REFERENCES studio_frame_approval(scene_revision_id,frame_id,id),
    UNIQUE(scene_revision_id,id)
);
CREATE TABLE studio_revision_scene (
    draft_id UUID NOT NULL,
    revision_id UUID NOT NULL,
    scene_id UUID NOT NULL,
    scene_revision_id UUID NOT NULL,
    position INTEGER NOT NULL CHECK (position >= 0),
    overlay_text TEXT NOT NULL DEFAULT '',
    clip_id UUID,
    PRIMARY KEY(revision_id,scene_id),
    UNIQUE(revision_id,position) DEFERRABLE INITIALLY DEFERRED,
    UNIQUE(revision_id,scene_id,scene_revision_id),
    FOREIGN KEY(draft_id,revision_id) REFERENCES studio_draft_revision(draft_id,id),
    FOREIGN KEY(draft_id,scene_id) REFERENCES studio_scene(draft_id,id),
    FOREIGN KEY(scene_id,scene_revision_id) REFERENCES studio_scene_revision(scene_id,id),
    FOREIGN KEY(scene_revision_id,clip_id) REFERENCES studio_scene_clip(scene_revision_id,id)
);
CREATE TABLE studio_revision_scene_frame (
    revision_id UUID NOT NULL,
    scene_id UUID NOT NULL,
    scene_revision_id UUID NOT NULL,
    frame_id UUID NOT NULL,
    PRIMARY KEY(revision_id,scene_id,frame_id),
    FOREIGN KEY(revision_id,scene_id,scene_revision_id) REFERENCES studio_revision_scene(revision_id,scene_id,scene_revision_id) ON DELETE CASCADE,
    FOREIGN KEY(scene_revision_id,frame_id) REFERENCES studio_scene_frame(scene_revision_id,id)
);
