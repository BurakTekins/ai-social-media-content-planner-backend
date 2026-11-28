package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.UUID;

/** Pure revision transformation; it has no access to AI or publishing providers. */
public record DraftRevision(UUID id, String brief, ArrayNode sources, String caption,
                            ObjectNode overlay, UUID imageAssetId, UUID finalVideoAssetId,
                            UUID exportAssetId, String exportStatus) {
    public DraftRevision(UUID id,String brief,ArrayNode sources,String caption,ObjectNode overlay,UUID imageAssetId) {
        this(id,brief,sources,caption,overlay,imageAssetId,null,null,"NONE");
    }
    public DraftRevision {
        if (id == null || brief == null || sources == null || caption == null || overlay == null || exportStatus == null) {
            throw new IllegalArgumentException("Revision fields are required");
        }
        if (!java.util.Set.of("NONE","READY","STALE").contains(exportStatus) || (exportStatus.equals("READY") && exportAssetId==null)) throw new IllegalArgumentException("Invalid export status");
        if (sources.size() > 10) throw new IllegalArgumentException("At most ten sources are allowed");
        sources = sources.deepCopy();
        overlay = overlay.deepCopy();
    }

    @Override public ArrayNode sources() { return sources.deepCopy(); }
    @Override public ObjectNode overlay() { return overlay.deepCopy(); }

    public DraftRevision editCaption(UUID expectedRevision, String newCaption) {
        if (!id.equals(expectedRevision)) throw new StaleRevisionException(id);
        if (newCaption == null) throw new IllegalArgumentException("Caption cannot be null");
        return new DraftRevision(UUID.randomUUID(), brief, sources, newCaption, overlay, imageAssetId, finalVideoAssetId, exportAssetId, exportStatus);
    }

    public static final class StaleRevisionException extends RuntimeException {
        private final UUID currentRevisionId;
        public StaleRevisionException(UUID currentRevisionId) {
            super("Taslak değişti.");
            this.currentRevisionId = currentRevisionId;
        }
        public UUID currentRevisionId() { return currentRevisionId; }
    }
}
