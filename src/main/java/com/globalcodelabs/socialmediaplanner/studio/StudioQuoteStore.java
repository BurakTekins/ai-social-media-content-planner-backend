package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.application.service.GenerationBudgetPolicy;
import com.globalcodelabs.socialmediaplanner.domain.enums.AiCapability;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;

/** Creates a persisted, revision-bound caption estimate without calling a provider. */
@Service
public class StudioQuoteStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final StudioIdempotency idempotency;
    private final GenerationBudgetPolicy policy;
    private final AiProviderFactory providers;
    private final String provider;
    private final String model;
    private final String brand;

    public StudioQuoteStore(JdbcTemplate jdbc, ObjectMapper json, StudioIdempotency idempotency,
                            GenerationBudgetPolicy policy, AiProviderFactory providers,
                            @Value("${studio.generation.provider:}") String provider,
                            @Value("${studio.generation.model:}") String model,
                            @Value("${studio.generation.brand:pilot}") String brand) {
        this.jdbc = jdbc; this.json = json; this.idempotency = idempotency;
        this.policy = policy; this.providers = providers;
        this.provider = provider; this.model = model; this.brand = brand;
    }

    @Transactional
    public JsonNode quoteCaption(UUID draftId, String key, JsonNode input) {
        if (!input.isObject() || !"CAPTION".equals(input.path("step").asText()) || !input.path("revisionId").isTextual())
            throw new IllegalArgumentException("A caption step and revisionId are required");
        input.fieldNames().forEachRemaining(name -> {
            if (!Set.of("revisionId", "step", "instruction").contains(name)) throw new IllegalArgumentException("Unexpected quote field");
        });
        if (input.has("instruction") && !input.get("instruction").isTextual()) throw new IllegalArgumentException("Invalid instruction");
        UUID revision = UUID.fromString(input.get("revisionId").asText());
        return idempotency.executeJson("operator", "quoteStep:" + draftId, key, input, () -> {
            if (provider.isBlank() || model.isBlank() || brand.isBlank() || !providers.supports(provider, AiCapability.TEXT))
                throw new IllegalStateException("Studio text model is not configured");
            var current = jdbc.query("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE", (rs, n) -> rs.getObject(1, UUID.class), draftId);
            if (current.isEmpty()) throw new NoSuchElementException("Draft not found");
            if (!current.getFirst().equals(revision)) throw new DraftRevision.StaleRevisionException(current.getFirst());
            if (jdbc.queryForObject("SELECT count(*) FROM studio_budget WHERE brand_key=?", Integer.class, brand) == 0)
                throw new IllegalStateException("Studio budget is not configured");
            var estimate = policy.estimate(new GenerationBudgetPolicy.Request(1, false, false, provider, model, null, null, null, null, null));
            long micros = estimate.totalCostUsd().multiply(BigDecimal.valueOf(1_000_000)).longValueExact();
            if (micros < 0 || estimate.textPricingSource() == null || estimate.textPricingSource().isBlank()) throw new IllegalStateException("Invalid model pricing");
            String priceVersion = priceVersion(estimate);
            UUID id = UUID.randomUUID();
            Instant expires = Instant.now().plusSeconds(300);
            jdbc.update("INSERT INTO studio_quote(id,draft_id,revision_id,brand_key,step,input,provider,model,amount_micros,price_version,expires_at) VALUES (?,?,?,?,?,CAST(? AS jsonb),?,?,?,?,?)",
                    id, draftId, revision, brand, "CAPTION", input.toString(), provider, model, micros, priceVersion, Timestamp.from(expires));
            var result = json.createObjectNode().put("id", id.toString());
            result.set("input", input.deepCopy());
            result.putObject("estimate").put("amountMicros", micros).put("currency", "USD");
            result.put("expiresAt", expires.toString()).put("priceVersion", priceVersion);
            return result;
        });
    }
    private String priceVersion(GenerationBudgetPolicy.Estimate estimate) {
        String snapshot = String.join("|", provider, model, estimate.textPricingSource(),
                estimate.textInputCostUsdPerMillionTokens().toPlainString(),
                estimate.textOutputCostUsdPerMillionTokens().toPlainString(),
                Integer.toString(estimate.estimatedInputTokens()), Integer.toString(estimate.estimatedOutputTokens()));
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(snapshot.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return estimate.textPricingSource() + ":" + java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

}
