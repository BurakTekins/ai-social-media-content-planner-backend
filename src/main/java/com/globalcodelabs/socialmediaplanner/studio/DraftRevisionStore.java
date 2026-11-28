package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.NoSuchElementException;
import java.util.UUID;

/** Persists immutable revisions and serializes edits on the draft row. */
@Repository
public class DraftRevisionStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public DraftRevisionStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional
    public void create(UUID draftId, DraftRevision revision) {
        jdbc.update("INSERT INTO studio_draft(id, current_revision_id) VALUES (?, ?)", draftId, revision.id());
        insertRevision(draftId, revision);
    }

    @Transactional(readOnly = true)
    public DraftRevision read(UUID draftId) {
        return load(draftId, false);
    }

    @Transactional
    public DraftRevision editCaption(UUID draftId, UUID expectedRevision, String caption) {
        var current = load(draftId, true);
        ensureUnpublished(draftId);
        var next = current.editCaption(expectedRevision, caption);
        insertRevision(draftId, next);
        copyScenes(draftId, current.id(), next.id());
        jdbc.update("UPDATE studio_draft SET current_revision_id = ?, updated_at = now() WHERE id = ?", next.id(), draftId);
        return next;
    }

    @Transactional
    public DraftRevision edit(UUID draftId, UUID expected, java.util.function.UnaryOperator<DraftRevision> transform) {
        var current = load(draftId, true);
        ensureUnpublished(draftId);
        if (!current.id().equals(expected)) throw new DraftRevision.StaleRevisionException(current.id());
        var next = transform.apply(current);
        insertRevision(draftId, next);
        copyScenes(draftId, current.id(), next.id());
        jdbc.update("UPDATE studio_draft SET current_revision_id = ?, updated_at = now() WHERE id = ?", next.id(), draftId);
        return next;
    }

    /** Completes a caption only while the inputs and target caption still match the quoted revision. */
    @Transactional
    public DraftRevision completeCaption(UUID draftId, UUID quotedRevision, String caption) {
        var current = load(draftId, true);
        ensureUnpublished(draftId);
        var quoted = loadRevision(draftId, quotedRevision);
        if (!current.brief().equals(quoted.brief()) || !current.sources().equals(quoted.sources()) || !current.caption().equals(quoted.caption())) {
            throw new DraftRevision.StaleRevisionException(current.id());
        }
        var next = current.editCaption(current.id(), caption);
        insertRevision(draftId, next);
        copyScenes(draftId, current.id(), next.id());
        jdbc.update("UPDATE studio_draft SET current_revision_id = ?, updated_at = now() WHERE id = ?", next.id(), draftId);
        return next;
    }

    private void ensureUnpublished(UUID draftId) {
        if (jdbc.queryForObject("SELECT count(*) FROM studio_publication WHERE draft_id=?",Integer.class,draftId)>0) throw new PublicationFrozenException();
    }
    public static final class PublicationFrozenException extends RuntimeException { }

    private DraftRevision load(UUID draftId, boolean lock) {
        var ids = jdbc.query("SELECT current_revision_id FROM studio_draft WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                (rs, n) -> rs.getObject(1, UUID.class), draftId);
        if (ids.isEmpty()) throw new NoSuchElementException("Draft not found");
        return loadRevision(draftId, ids.getFirst());
    }

    @Transactional(readOnly = true)
    public java.util.List<UUID> listIds() {
        return jdbc.query("SELECT id FROM studio_draft ORDER BY updated_at DESC, id", (rs, n) -> rs.getObject(1, UUID.class));
    }

    @Transactional(readOnly = true)
    public DraftRevision readRevision(UUID draftId, UUID revisionId) {
        return loadRevision(draftId, revisionId);
    }

    private DraftRevision loadRevision(UUID draftId, UUID revisionId) {
        var revisions = jdbc.query("SELECT brief, sources::text, caption, overlay::text, image_asset_id, final_video_asset_id, export_asset_id, export_status FROM studio_draft_revision WHERE id = ? AND draft_id = ?",
                (rs, n) -> {
                    try {
                        return new DraftRevision(revisionId, rs.getString(1), (ArrayNode) json.readTree(rs.getString(2)),
                                rs.getString(3), (ObjectNode) json.readTree(rs.getString(4)), rs.getObject(5, UUID.class), rs.getObject(6, UUID.class), rs.getObject(7, UUID.class), rs.getString(8));
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException("Invalid persisted revision", e);
                    }
                }, revisionId, draftId);
        if (revisions.isEmpty()) throw new NoSuchElementException("Revision not found");
        return revisions.getFirst();
    }

    private void copyScenes(UUID draftId, UUID previous, UUID next) {
        jdbc.update("INSERT INTO studio_revision_scene(draft_id,revision_id,scene_id,scene_revision_id,position,overlay_text,clip_id) SELECT draft_id,?,scene_id,scene_revision_id,position,overlay_text,clip_id FROM studio_revision_scene WHERE draft_id=? AND revision_id=?",next,draftId,previous);
        jdbc.update("INSERT INTO studio_revision_scene_frame(revision_id,scene_id,scene_revision_id,frame_id) SELECT ?,scene_id,scene_revision_id,frame_id FROM studio_revision_scene_frame WHERE revision_id=?",next,previous);
    }

    private void insertRevision(UUID draftId, DraftRevision revision) {
        jdbc.update("INSERT INTO studio_draft_revision(id, draft_id, brief, sources, caption, overlay, image_asset_id, final_video_asset_id, export_asset_id, export_status) VALUES (?, ?, ?, CAST(? AS jsonb), ?, CAST(? AS jsonb), ?, ?, ?, ?)",
                revision.id(), draftId, revision.brief(), revision.sources().toString(), revision.caption(),
                revision.overlay().toString(), revision.imageAssetId(), revision.finalVideoAssetId(), revision.exportAssetId(), revision.exportStatus());
    }
}
