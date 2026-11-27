package com.globalcodelabs.socialmediaplanner.studio;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.NoSuchElementException;
import java.util.UUID;

/** Stores asset bytes in PostgreSQL; this repository does not expose a public file path. */
@Repository
public class StudioAssetStore {
    private final JdbcTemplate jdbc;
    private final StudioAssetValidator validator;

    public StudioAssetStore(JdbcTemplate jdbc, StudioAssetValidator validator) {
        this.jdbc = jdbc;
        this.validator = validator;
    }

    @Transactional
    public UUID store(String name, String mime, byte[] content) {
        validator.validate(name, mime, content);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO studio_asset(id, mime_type, original_filename, content) VALUES (?,?,?,?)", id, mime, name, content);
        return id;
    }

    @Transactional(readOnly = true)
    public Asset read(UUID id) {
        var found = jdbc.query("SELECT mime_type, content FROM studio_asset WHERE id = ?",
                (rs, n) -> new Asset(id, rs.getString(1), rs.getBytes(2)), id);
        if (found.isEmpty()) throw new NoSuchElementException("Asset not found");
        return found.getFirst();
    }

    public record Asset(UUID id, String mimeType, byte[] content) {
        public Asset { content = content.clone(); }
        @Override public byte[] content() { return content.clone(); }
    }
}
