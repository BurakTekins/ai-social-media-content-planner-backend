package com.globalcodelabs.socialmediaplanner.studio;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.UUID;

/** Atomically consumes a quote, reserves its estimate, and records one queued job. */
@Repository
public class StudioReservationStore {
    private final JdbcTemplate jdbc;
    public StudioReservationStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional
    public UUID reserve(UUID draftId, UUID quoteId) {
        var rows = jdbc.query("SELECT revision_id, brand_key, amount_micros, expires_at, consumed_at FROM studio_quote WHERE id=? AND draft_id=? FOR UPDATE",
                (rs, n) -> new Quote(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3),
                        rs.getTimestamp(4).toInstant(), rs.getTimestamp(5) != null), quoteId, draftId);
        if (rows.isEmpty()) throw new NoSuchElementException("Quote not found");
        var quote = rows.getFirst();
        if (quote.consumed()) throw new ReservationException("QUOTE_USED");
        if (!quote.expires().isAfter(Instant.now())) throw new ReservationException("QUOTE_EXPIRED");
        var current = jdbc.queryForObject("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE", UUID.class, draftId);
        if (!quote.revision().equals(current)) throw new ReservationException("STALE_REVISION");
        int updated = jdbc.update("UPDATE studio_budget SET reserved_micros=reserved_micros+? WHERE brand_key=? AND ?::numeric <= limit_micros::numeric - spent_micros::numeric - reserved_micros::numeric",
                quote.amount(), quote.brand(), quote.amount());
        if (updated == 0) throw new ReservationException("BUDGET_EXCEEDED");
        jdbc.update("UPDATE studio_quote SET consumed_at=now() WHERE id=?", quoteId);
        UUID jobId = UUID.randomUUID();
        jdbc.update("INSERT INTO studio_job(id,draft_id,quote_id,state,reserved_micros) VALUES (?,?,?,'QUEUED',?)", jobId, draftId, quoteId, quote.amount());
        return jobId;
    }

    private record Quote(UUID revision, String brand, long amount, Instant expires, boolean consumed) { }
    public static final class ReservationException extends RuntimeException {
        private final String code;
        public ReservationException(String code) { super(code); this.code = code; }
        public String code() { return code; }
    }
}
