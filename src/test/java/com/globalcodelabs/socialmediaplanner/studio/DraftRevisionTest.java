package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DraftRevisionTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void captionEditPreservesPosterAndSourcesAndCreatesNewRevision() {
        UUID poster = UUID.randomUUID();
        var sources = mapper.createArrayNode();
        sources.addObject().put("kind", "CANVA").put("assetId", poster.toString());
        sources.addObject().put("kind", "DOCUMENT").put("assetId", UUID.randomUUID().toString());
        var original = new DraftRevision(UUID.randomUUID(), "brief", sources, "old", mapper.createObjectNode(), poster);
        var changed = original.editCaption(original.id(), "new");
        assertEquals("new", changed.caption());
        assertEquals("old", original.caption());
        assertEquals(poster, changed.imageAssetId());
        assertEquals(original.sources(), changed.sources());
        assertNotEquals(original.id(), changed.id());
        sources.removeAll();
        assertEquals(2, changed.sources().size());
        changed.sources().removeAll();
        assertEquals(2, changed.sources().size());
    }

    @Test
    void staleEditReportsCurrentRevision() {
        var revision = new DraftRevision(UUID.randomUUID(), "", mapper.createArrayNode(), "", mapper.createObjectNode(), null);
        var error = assertThrows(DraftRevision.StaleRevisionException.class,
                () -> revision.editCaption(UUID.randomUUID(), "new"));
        assertEquals(revision.id(), error.currentRevisionId());
    }
}
