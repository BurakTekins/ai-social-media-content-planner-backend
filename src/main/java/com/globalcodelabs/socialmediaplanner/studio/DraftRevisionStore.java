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
        var next = load(draftId, true).editCaption(expectedRevision, caption);
        insertRevision(draftId, next);
        jdbc.update("UPDATE studio_draft SET current_revision_id = ?, updated_at = now() WHERE id = ?", next.id(), draftId);
        return next;
    }

    @Transactional
    public DraftRevision edit(UUID draftId, UUID expected, java.util.function.UnaryOperator<DraftRevision> transform) {
        var current = load(draftId, true);
        if (!current.id().equals(expected)) throw new DraftRevision.StaleRevisionException(current.id());
        var next = transform.apply(current);
        insertRevision(draftId, next);
        jdbc.update("UPDATE studio_draft SET current_revision_id = ?, updated_at = now() WHERE id = ?", next.id(), draftId);
        return next;
    }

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
        var revisions = jdbc.query("SELECT brief, sources::text, caption, overlay::text, image_asset_id FROM studio_draft_revision WHERE id = ? AND draft_id = ?",
                (rs, n) -> {
                    try {
                        return new DraftRevision(revisionId, rs.getString(1), (ArrayNode) json.readTree(rs.getString(2)),
                                rs.getString(3), (ObjectNode) json.readTree(rs.getString(4)), rs.getObject(5, UUID.class));
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException("Invalid persisted revision", e);
                    }
                }, revisionId, draftId);
        if (revisions.isEmpty()) throw new NoSuchElementException("Revision not found");
        return revisions.getFirst();
    }

    private void insertRevision(UUID draftId, DraftRevision revision) {
        jdbc.update("INSERT INTO studio_draft_revision(id, draft_id, brief, sources, caption, overlay, image_asset_id) VALUES (?, ?, ?, CAST(? AS jsonb), ?, CAST(? AS jsonb), ?)",
                revision.id(), draftId, revision.brief(), revision.sources().toString(), revision.caption(),
                revision.overlay().toString(), revision.imageAssetId());
    }
}
