package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.Supplier;

/** Must run inside the same transaction as the side effect. */
@Component
public class StudioIdempotency {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public StudioIdempotency(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public JsonNode execute(String principal, String operation, String key, byte[] request, Supplier<JsonNode> action) {
        if (key == null || key.length() < 8 || key.length() > 128 || key.isBlank()) {
            throw new IllegalArgumentException("Invalid Idempotency-Key");
        }
        String digest = hash(request);
        String lockName = principal.length() + ":" + principal + operation.length() + ":" + operation + key;
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, lockName);
        var rows = jdbc.query("SELECT request_hash, response_body::text FROM studio_idempotency WHERE principal = ? AND operation = ? AND idempotency_key = ?",
                (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, principal, operation, key);
        if (!rows.isEmpty()) {
            if (!MessageDigest.isEqual(rows.getFirst()[0].getBytes(StandardCharsets.US_ASCII), digest.getBytes(StandardCharsets.US_ASCII))) {
                throw new ConflictException();
            }
            try { return mapper.readTree(rows.getFirst()[1]); }
            catch (Exception e) { throw new IllegalStateException("Invalid saved response", e); }
        }
        JsonNode result = action.get();
        jdbc.update("INSERT INTO studio_idempotency(principal, operation, idempotency_key, request_hash, response_status, response_body) VALUES (?,?,?,?,?,CAST(? AS jsonb))",
                principal, operation, key, digest, 200, result.toString());
        try { return mapper.readTree(result.toString()); }
        catch (Exception e) { throw new IllegalStateException("Invalid generated response", e); }
    }

    /** JSON object member order does not change the meaning of a request. */
    @Transactional(propagation = Propagation.MANDATORY)
    public JsonNode executeJson(String principal, String operation, String key, JsonNode request, Supplier<JsonNode> action) {
        return execute(principal, operation, key, canonical(request).toString().getBytes(StandardCharsets.UTF_8), action);
    }

    private JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var sorted = mapper.createObjectNode();
            var names = new java.util.TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            names.forEach(name -> sorted.set(name, canonical(value.get(name))));
            return sorted;
        }
        if (value.isArray()) {
            var array = mapper.createArrayNode();
            value.forEach(element -> array.add(canonical(element)));
            return array;
        }
        return value;
    }

    private static String hash(byte[] request) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(request)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public static final class ConflictException extends RuntimeException {
        public ConflictException() { super("IDEMPOTENCY_CONFLICT"); }
    }
}
