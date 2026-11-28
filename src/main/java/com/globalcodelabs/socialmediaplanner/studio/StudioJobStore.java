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
        return accept(draftId, key, input, step -> true);
    }

    @Transactional
    public JsonNode accept(UUID draftId, String key, JsonNode input, java.util.function.BooleanSupplier canRun) {
        return accept(draftId,key,input,step->canRun.getAsBoolean());
    }

    @Transactional
    public JsonNode accept(UUID draftId, String key, JsonNode input, java.util.function.Predicate<String> canRun) {
        return accept(draftId,key,input,canRun,null);
    }

    @Transactional
    public JsonNode accept(UUID draftId, String key, JsonNode input, java.util.function.Predicate<String> canRun, String requiredMode) {
        if (!input.isObject() || input.size() != 1 || !input.path("quoteId").isTextual()) throw new IllegalArgumentException("quoteId is required");
        UUID quoteId = UUID.fromString(input.get("quoteId").asText());
        return idempotency.executeJson("operator", "acceptQuote:" + draftId, key, input, () -> {
            var runnable = jdbc.query("SELECT step, prompt_snapshot, execution_mode FROM studio_quote WHERE id=? AND draft_id=?", (rs,n) -> new String[]{rs.getString(1),rs.getString(2),rs.getString(3)}, quoteId,draftId);
            if(runnable.isEmpty()) throw new NoSuchElementException("Quote not found");
            if(requiredMode!=null && !requiredMode.equals(runnable.getFirst()[2])) throw new IllegalStateException("Quote execution mode changed");
            if(!canRun.test(runnable.getFirst()[0])) throw new IllegalStateException("Generation worker is not available");
            if(!java.util.Set.of("CAPTION","IMAGE","STORYBOARD","KEYFRAME","CLIP").contains(runnable.getFirst()[0]) || runnable.getFirst()[1]==null || runnable.getFirst()[1].isBlank())
                throw new IllegalStateException("Quote has no runnable caption snapshot");
            return read(reservations.reserve(draftId, quoteId));
        });
    }

    @Transactional(readOnly = true)
    public JsonNode read(UUID jobId) {
        var result = jdbc.query("SELECT j.draft_id,j.state,j.result_revision_id,j.error_code,q.amount_micros,q.price_version,e.reconciled_micros,e.reconciliation_evidence FROM studio_job j LEFT JOIN studio_quote q ON q.id=j.quote_id LEFT JOIN studio_provider_evidence e ON e.job_id=j.id WHERE j.id=?",
                (rs, n) -> {
                    var job = json.createObjectNode().put("id",jobId.toString()).put("draftId",rs.getObject(1,UUID.class).toString()).put("state",rs.getString(2));
                    var costs = job.putArray("costs");
                    if(rs.getString(6)!=null) { var estimate = costs.addObject().put("kind","ESTIMATE").put("scope","JOB").put("evidence",rs.getString(6));
                    estimate.putObject("amount").put("amountMicros",rs.getLong(5)).put("currency","USD"); }
                    Long actual=rs.getObject(7,Long.class); if(actual!=null) {var cost=costs.addObject().put("kind","RECONCILED").put("scope","JOB").put("evidence",rs.getString(8)); cost.putObject("amount").put("amountMicros",actual).put("currency","USD");}
                    UUID revision=rs.getObject(3,UUID.class); if(revision!=null)job.put("resultRevisionId",revision.toString());
                    String error=rs.getString(4); if(error!=null)job.put("errorCode",error);
                    return (JsonNode)job;
                }, jobId);
        if(result.isEmpty()) throw new NoSuchElementException("Job not found");
        return result.getFirst();
    }
    @Transactional(readOnly = true)
    public JsonNode list(UUID draftId) {
        if (jdbc.queryForObject("SELECT count(*) FROM studio_draft WHERE id=?",Integer.class,draftId)==0) throw new NoSuchElementException("Draft not found");
        var jobs=json.createArrayNode();
        for(UUID id:jdbc.query("SELECT id FROM studio_job WHERE draft_id=? ORDER BY created_at DESC,id",(rs,n)->rs.getObject(1,UUID.class),draftId)) jobs.add(read(id));
        return jobs;
    }

}
