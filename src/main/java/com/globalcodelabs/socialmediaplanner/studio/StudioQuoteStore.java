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
    private final DraftRevisionStore drafts;
    private final StudioAssetStore assets;
    private final com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor extractor;
    private final String provider;
    private final String model;
    private final String imageProvider;
    private final String imageModel;
    private final String brand;
    private final long mockClipMicros;
    private final long liveClipMicros;
    private final boolean liveEnabled;
    private final long referenceMicros;
    private final com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderProperties providerProperties;

    public StudioQuoteStore(JdbcTemplate jdbc, ObjectMapper json, StudioIdempotency idempotency,
                            GenerationBudgetPolicy policy, AiProviderFactory providers,
                            DraftRevisionStore drafts, StudioAssetStore assets,
                            com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor extractor,
                            @Value("${studio.generation.provider:}") String provider,
                            @Value("${studio.generation.model:}") String model,
                            @Value("${studio.generation.image-provider:${studio.generation.provider:}}") String imageProvider,
                            @Value("${studio.generation.image-model:${studio.generation.model:}}") String imageModel,
                            @Value("${studio.generation.brand:pilot}") String brand,
                            @Value("${studio.generation.mock-clip-estimate-micros:-1}") long mockClipMicros,
                            @Value("${studio.generation.live.clip-reservation-micros:-1}") long liveClipMicros,
                            @Value("${studio.generation.live.enabled:false}") boolean liveEnabled,
                            @Value("${studio.generation.reference-reservation-micros:-1}") long referenceMicros,
                            com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderProperties providerProperties) {
        this.jdbc = jdbc; this.json = json; this.idempotency = idempotency;
        this.policy = policy; this.providers = providers; this.drafts = drafts; this.assets = assets; this.extractor = extractor;
        this.provider = provider; this.model = model; this.imageProvider=imageProvider; this.imageModel=imageModel; this.brand = brand; this.mockClipMicros=mockClipMicros; this.liveClipMicros=liveClipMicros; this.liveEnabled=liveEnabled; this.referenceMicros=referenceMicros; this.providerProperties=providerProperties;
    }

    @Transactional
    public JsonNode quoteCaption(UUID draftId, String key, JsonNode input) {
        if (!input.isObject() || !Set.of("CAPTION","IMAGE","STORYBOARD","KEYFRAME","CLIP").contains(input.path("step").asText()) || !input.path("revisionId").isTextual())
            throw new IllegalArgumentException("A caption step and revisionId are required");
        input.fieldNames().forEachRemaining(name -> {
            if (!(input.path("step").asText().equals("CLIP") ? Set.of("revisionId", "step", "instruction", "sceneId", "sceneRevisionId", "frameId", "approvalId") : input.path("step").asText().equals("KEYFRAME") ? Set.of("revisionId", "step", "instruction", "sceneId", "sceneRevisionId") : Set.of("revisionId", "step", "instruction")).contains(name)) throw new IllegalArgumentException("Unexpected quote field");
        });
        if (input.has("instruction") && !input.get("instruction").isTextual()) throw new IllegalArgumentException("Invalid instruction");
        if(Set.of("KEYFRAME","CLIP").contains(input.path("step").asText()) && (!input.path("sceneId").isTextual() || !input.path("sceneRevisionId").isTextual())) throw new IllegalArgumentException("Scene and scene revision required");
        if(input.path("step").asText().equals("CLIP") && (!input.path("frameId").isTextual() || !input.path("approvalId").isTextual())) throw new IllegalArgumentException("Frame and approval required");
        UUID revision = UUID.fromString(input.get("revisionId").asText());
        return idempotency.executeJson("operator", "quoteStep:" + draftId, key, input, () -> {
            boolean liveClip=input.path("step").asText().equals("CLIP") && providerProperties.getMode()==com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode.REAL;
            if (brand.isBlank() || (!liveClip && (provider.isBlank() || model.isBlank() || !providers.supports(provider, AiCapability.TEXT)))) throw new IllegalStateException("Studio model is not configured");
            if(liveClip && (!liveEnabled || liveClipMicros<1 || !providers.supports("gemini",AiCapability.VIDEO))) throw new IllegalStateException("Live clip model is not configured");
            var current = jdbc.query("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE", (rs, n) -> rs.getObject(1, UUID.class), draftId);
            if (current.isEmpty()) throw new NoSuchElementException("Draft not found");
            if (!current.getFirst().equals(revision)) throw new DraftRevision.StaleRevisionException(current.getFirst());
            if (jdbc.queryForObject("SELECT count(*) FROM studio_budget WHERE brand_key=?", Integer.class, brand) == 0)
                throw new IllegalStateException("Studio budget is not configured");
            String step=input.path("step").asText();
            if(Set.of("KEYFRAME","IMAGE").contains(step) && (imageProvider.isBlank() || imageModel.isBlank() || !providers.supports(imageProvider,AiCapability.IMAGE))) throw new IllegalStateException("Studio image model is not configured");
            String sceneDescription="";
            if(Set.of("KEYFRAME","CLIP").contains(step)) {
                UUID scene=UUID.fromString(input.path("sceneId").asText()), version=UUID.fromString(input.path("sceneRevisionId").asText());
                var descriptions=jdbc.query("SELECT s.description FROM studio_revision_scene r JOIN studio_scene_revision s ON s.id=r.scene_revision_id WHERE r.draft_id=? AND r.revision_id=? AND r.scene_id=? AND r.scene_revision_id=?",(rs,n)->rs.getString(1),draftId,revision,scene,version);
                if(descriptions.size()!=1) throw new IllegalArgumentException("Scene revision not found");
                sceneDescription=descriptions.getFirst();
                if(step.equals("CLIP")) {
                    if(!liveClip && (providerProperties.getMode()!=com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode.MOCK || mockClipMicros<0)) throw new IllegalStateException("Mock clip estimate is not configured");
                    if(liveClip) {
                        Integer duration=jdbc.queryForObject("SELECT duration_seconds FROM studio_scene_revision WHERE id=? AND scene_id=?",Integer.class,version,scene);
                        if(duration==null || duration<3 || duration>15 || liveClipMicros<69504L*duration) throw new IllegalStateException("Clip duration or reservation is invalid");
                    }
                    UUID frame=UUID.fromString(input.path("frameId").asText()),approval=UUID.fromString(input.path("approvalId").asText());
                    int approved=jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene_frame f JOIN studio_frame_approval a ON a.scene_revision_id=f.scene_revision_id AND a.frame_id=f.frame_id WHERE f.revision_id=? AND f.scene_id=? AND f.scene_revision_id=? AND f.frame_id=? AND a.id=?",Integer.class,revision,scene,version,frame,approval);
                    if(approved!=1) throw new StudioSceneStore.SceneException("FRAME_NOT_APPROVED");
                }
            }
            var snapshot=drafts.readRevision(draftId,revision);
            int referenceCount=0;for(JsonNode source:snapshot.sources())if(source.path("kind").asText().equals("PHOTO") && source.path("use").asText().equals("REFERENCE")) referenceCount++;
            if(referenceCount>4)throw new IllegalArgumentException("At most four reference photos are supported");
            String targetProvider=Set.of("IMAGE","KEYFRAME").contains(step)?imageProvider:provider;
            if(referenceCount>0 && !step.equals("CLIP") && providerProperties.getMode()==com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode.REAL && !targetProvider.equalsIgnoreCase("gemini"))throw new IllegalArgumentException("Selected provider does not accept reference photos for this step");
            if(referenceCount>0 && !step.equals("CLIP") && providerProperties.getMode()==com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode.REAL && referenceMicros<1)throw new IllegalStateException("Reference photo estimate is not configured");
            long referenceBytes=0;for(JsonNode source:snapshot.sources())if(source.path("kind").asText().equals("PHOTO") && source.path("use").asText().equals("REFERENCE")) referenceBytes+=assets.read(UUID.fromString(source.path("assetId").asText())).content().length;
            if(referenceBytes>StudioAssetValidator.MAX_BYTES)throw new IllegalArgumentException("Reference photos exceed the combined size limit");
            String prompt = snapshotPrompt(snapshot, input.path("instruction").asText(""));
            if(step.equals("CAPTION")) prompt = "Return only a JSON object with a nonempty text string and a hashtags array of strings.\n" + prompt;
            if(step.equals("STORYBOARD")) prompt = "STUDIO_STORYBOARD: Return a JSON object with a scenes array. Each scene must have description (string), durationSeconds (integer 3 to 15), overlayText (string). At most 10 scenes.\n"+prompt.replaceFirst("^Write only a social media caption.\\n", "");
            if(step.equals("KEYFRAME")) prompt = "STUDIO_KEYFRAME: Create one portrait keyframe for this scene: "+sceneDescription+"\n"+prompt.replaceFirst("^Write only a social media caption.\\n", "");
            if(step.equals("CLIP")) prompt="Use the approved image as the first frame of a video for this scene: "+sceneDescription+"\n"+prompt.replaceFirst("^Write only a social media caption.\\n", "").replace("A reference photo is attached.","Use the approved frame as the visual reference.");
            if(step.equals("IMAGE")) prompt = "STUDIO_IMAGE: Create one portrait social media image.\n"+prompt.replaceFirst("^Write only a social media caption.\\n", "");
            boolean imageStep=Set.of("IMAGE","KEYFRAME").contains(step);
            var estimate = liveClip ? null : policy.estimate(new GenerationBudgetPolicy.Request(1, imageStep, false, provider, model, imageStep ? imageProvider : null, imageStep ? imageModel : null, null, null, null));
            long micros = liveClip ? liveClipMicros : step.equals("CLIP") ? mockClipMicros : estimate.totalCostUsd().multiply(BigDecimal.valueOf(1_000_000)).longValueExact();
            if(referenceCount>0 && !step.equals("CLIP") && providerProperties.getMode()==com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode.REAL) micros=Math.addExact(micros,Math.multiplyExact(referenceMicros,(long)referenceCount));
            if (micros < 0 || (providerProperties.getMode()==com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode.REAL && micros==0) || (!liveClip && (estimate.textPricingSource() == null || estimate.textPricingSource().isBlank()))) throw new IllegalStateException("Invalid model pricing");
            String priceVersion = liveClip ? "gemini-omni-1.2-flash-720p-estimate-2026-11-28:"+micros : step.equals("CLIP") ? "mock-clip-v1:"+micros : priceVersion(estimate) + (imageStep ? ":"+imageProvider+":"+imageModel+":"+estimate.imagePricingSource()+":"+estimate.imageCostUsd().toPlainString() : "");
            if(referenceCount>0) priceVersion += ":reference-count="+referenceCount+":reserved="+micros;
            UUID id = UUID.randomUUID();
            Instant expires = Instant.now().plusSeconds(300);
            jdbc.update("INSERT INTO studio_quote(id,draft_id,revision_id,brand_key,step,input,provider,model,amount_micros,price_version,expires_at,prompt_snapshot,execution_mode) VALUES (?,?,?,?,?,CAST(? AS jsonb),?,?,?,?,?,?,?)",
                    id, draftId, revision, brand, step, input.toString(), liveClip ? "gemini" : imageStep ? imageProvider : provider, liveClip ? "gemini-omni-1.2-flash" : imageStep ? imageModel : model, micros, priceVersion, Timestamp.from(expires), prompt, providerProperties.getMode().name());
            var result = json.createObjectNode().put("id", id.toString());
            result.set("input", input.deepCopy());
            result.putObject("estimate").put("amountMicros", micros).put("currency", "USD");
            result.put("expiresAt", expires.toString()).put("priceVersion", priceVersion);
            return result;
        });
    }
    private String snapshotPrompt(DraftRevision revision, String instruction) {
        var prompt = new StringBuilder("Write only a social media caption.\nBrief: ").append(revision.brief())
                .append("\nCurrent caption: ").append(revision.caption()).append("\nInstruction: ").append(instruction)
                .append("\nSource context:\n");
        for (JsonNode source : revision.sources()) {
            String text = switch (source.path("kind").asText()) {
                case "TEXT" -> source.path("text").asText();
                case "WEB_URL" -> extractor.extract(com.globalcodelabs.socialmediaplanner.domain.enums.ContentSourceType.LINK, source.path("url").asText());
                case "DOCUMENT" -> {
                    var asset = assets.read(UUID.fromString(source.path("assetId").asText()));
                    String extension = switch (asset.mimeType()) {
                        case "application/pdf" -> "pdf";
                        case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx";
                        case "text/plain" -> "txt";
                        default -> throw new IllegalArgumentException("Unsupported document");
                    };
                    yield extractor.extractDocumentBytes(extension, asset.content());
                }
                case "PHOTO" -> {
                    yield source.path("use").asText().equals("REFERENCE") ? "A reference photo is attached." : "";
                }
                case "CANVA" -> "";
                default -> throw new IllegalArgumentException("Unsupported source");
            };
            if ((long) prompt.length() + text.length() > 200_000) throw new IllegalArgumentException("Source context is too large");
            prompt.append(text).append('\n');
        }
        if (prompt.length() > 200_000) throw new IllegalArgumentException("Source context is too large");
        return prompt.toString();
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
