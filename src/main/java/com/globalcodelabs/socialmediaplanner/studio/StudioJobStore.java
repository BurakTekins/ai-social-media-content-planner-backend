package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.NoSuchElementException;
import java.util.UUID;

/** Records idempotent quote acceptance; execution is deliberately a separate concern. */
@Service
public class StudioJobStore {
    private final StudioIdempotency idempotency;
    private final StudioReservationStore reservations;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public StudioJobStore(StudioIdempotency idempotency, StudioReservationStore reservations, JdbcTemplate jdbc, ObjectMapper json) {
        this.idempotency = idempotency; this.reservations = reservations; this.jdbc = jdbc; this.json = json;
    }

    @Transactional
    public JsonNode accept(UUID draftId, String key, JsonNode input) {
        if (!input.isObject() || input.size() != 1 || !input.path("quoteId").isTextual()) throw new IllegalArgumentException("quoteId is required");
        UUID quoteId = UUID.fromString(input.get("quoteId").asText());
        return idempotency.executeJson("operator", "acceptQuote:" + draftId, key, input, () -> read(reservations.reserve(draftId, quoteId)));
    }

    @Transactional(readOnly = true)
    public JsonNode read(UUID jobId) {
        var result = jdbc.query("SELECT j.draft_id,j.state,j.result_revision_id,j.error_code,q.amount_micros,q.price_version FROM studio_job j JOIN studio_quote q ON q.id=j.quote_id WHERE j.id=?",
                (rs, n) -> {
                    var job = json.createObjectNode().put("id",jobId.toString()).put("draftId",rs.getObject(1,UUID.class).toString()).put("state",rs.getString(2));
                    var costs = job.putArray("costs");
                    var estimate = costs.addObject().put("kind","ESTIMATE").put("scope","JOB").put("evidence",rs.getString(6));
                    estimate.putObject("amount").put("amountMicros",rs.getLong(5)).put("currency","USD");
                    UUID revision=rs.getObject(3,UUID.class); if(revision!=null)job.put("resultRevisionId",revision.toString());
                    String error=rs.getString(4); if(error!=null)job.put("errorCode",error);
                    return (JsonNode)job;
                }, jobId);
        if(result.isEmpty()) throw new NoSuchElementException("Job not found");
        return result.getFirst();
    }
}
