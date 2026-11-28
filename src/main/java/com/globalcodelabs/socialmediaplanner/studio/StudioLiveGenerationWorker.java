package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.domain.enums.AiCapability;
import com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiGenerationRequest;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderFactory;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;

/** Live text and keyframe work. Uncertain outcomes are retained for manual reconciliation. */
@Component
@ConditionalOnProperty(name={"studio.enabled","studio.generation.worker.enabled","studio.generation.live.enabled"},havingValue="true")
public class StudioLiveGenerationWorker {
    private final JdbcTemplate jdbc; private final TransactionTemplate tx; private final AiProviderProperties properties;
    private final AiProviderFactory factory; private final DraftRevisionStore drafts; private final StudioSceneStore scenes;
    private final StudioAssetStore assets; private final ObjectMapper json;
    public StudioLiveGenerationWorker(JdbcTemplate jdbc,org.springframework.transaction.PlatformTransactionManager manager,AiProviderProperties properties,
            AiProviderFactory factory,DraftRevisionStore drafts,StudioSceneStore scenes,StudioAssetStore assets,ObjectMapper json) {
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.properties=properties;this.factory=factory;this.drafts=drafts;this.scenes=scenes;this.assets=assets;this.json=json;
    }
    @Scheduled(fixedDelayString="${studio.generation.worker.delay-ms:5000}")
    public void run() {
        if(properties.getMode()!=IntegrationMode.REAL)return;
        Work work=tx.execute(status->{
            var rows=jdbc.query("SELECT j.id,j.draft_id,q.revision_id,q.brand_key,j.reserved_micros,q.prompt_snapshot,q.input::text,q.step,q.provider,q.model FROM studio_job j JOIN studio_quote q ON q.id=j.quote_id WHERE j.state='QUEUED' AND q.execution_mode='REAL' AND q.step IN ('CAPTION','IMAGE','STORYBOARD','KEYFRAME') ORDER BY j.created_at FOR UPDATE OF j SKIP LOCKED LIMIT 1",(rs,n)->new Work(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getLong(5),rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10)));
            if(rows.isEmpty())return null; var w=rows.getFirst();
            UUID current=jdbc.queryForObject("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",UUID.class,w.draft());
            jdbc.queryForObject("SELECT brand_key FROM studio_budget WHERE brand_key=? FOR UPDATE",String.class,w.brand());
            if(jdbc.queryForObject("SELECT count(*) FROM studio_provider_evidence e JOIN studio_job j ON j.id=e.job_id JOIN studio_quote q ON q.id=j.quote_id WHERE q.brand_key=? AND e.reconciled_at IS NULL AND j.state IN ('RUNNING','REVIEW_REQUIRED')",Integer.class,w.brand())>0)return null;
            var before=drafts.readRevision(w.draft(),w.revision());var now=drafts.read(w.draft());
            boolean stale=!now.brief().equals(before.brief()) || !now.sources().equals(before.sources()) || !now.caption().equals(before.caption()) || jdbc.queryForObject("SELECT count(*) FROM studio_publication WHERE draft_id=?",Integer.class,w.draft())>0;
            if(w.step().equals("IMAGE")) stale |= !java.util.Objects.equals(now.imageAssetId(),before.imageAssetId());
            if(w.step().equals("KEYFRAME")) try {
                var in=json.readTree(w.input());UUID scene=UUID.fromString(in.path("sceneId").asText()),version=UUID.fromString(in.path("sceneRevisionId").asText());
                stale |= jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene WHERE revision_id=? AND scene_id=? AND scene_revision_id=?",Integer.class,current,scene,version)!=1;
            } catch(Exception invalid) {stale=true;}
            if(stale || w.prompt()==null || w.prompt().isBlank()) {
                jdbc.update("UPDATE studio_job SET state='FAILED',error_code='STALE_OR_INVALID_INPUT' WHERE id=?",w.id());
                if(jdbc.update("UPDATE studio_budget SET reserved_micros=reserved_micros-? WHERE brand_key=? AND reserved_micros>=?",w.reserved(),w.brand(),w.reserved())!=1)throw new IllegalStateException("Reservation missing");
                return null;
            }
            jdbc.update("INSERT INTO studio_provider_evidence(job_id) VALUES (?)",w.id());
            jdbc.update("UPDATE studio_job SET state='RUNNING',started_at=now() WHERE id=?",w.id());return w;
        });
        if(work==null)return;
        try {
            var capability=java.util.Set.of("KEYFRAME","IMAGE").contains(work.step())?AiCapability.IMAGE:AiCapability.TEXT;
            var result=factory.resolve(work.provider()).generate(new AiGenerationRequest(work.provider(),capability,work.prompt(),work.model(),null,StudioReferenceImages.read(drafts.readRevision(work.draft(),work.revision()),assets)));
            String evidence=result.providerResponseId()!=null?result.providerResponseId():result.providerRequestId();
            tx.executeWithoutResult(status->jdbc.update("UPDATE studio_provider_evidence SET interaction_id=? WHERE job_id=?",evidence,work.id()));
            tx.executeWithoutResult(status->{
                UUID current=jdbc.queryForObject("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",UUID.class,work.draft());
                String state=jdbc.queryForObject("SELECT state FROM studio_job WHERE id=? FOR UPDATE",String.class,work.id());if(!"RUNNING".equals(state))return;
                var before=drafts.readRevision(work.draft(),work.revision());var now=drafts.read(work.draft());
                if(!now.brief().equals(before.brief()) || !now.sources().equals(before.sources()) || !now.caption().equals(before.caption()))throw new DraftRevision.StaleRevisionException(current);
                UUID revision;
                try {
                    if(java.util.Set.of("KEYFRAME","IMAGE").contains(work.step())) {
                        String output=result.output();
                        if(output==null)throw new IllegalStateException("Provider returned no image");
                        int separator=output.indexOf(',');if(separator<0 || output.length()>StudioAssetValidator.MAX_BYTES*4L/3+100)throw new IllegalStateException("Provider returned no inline image");
                        String prefix=output.substring(0,separator+1);
                        String mime=switch(prefix){case "data:image/png;base64," -> "image/png";case "data:image/jpeg;base64," -> "image/jpeg";case "data:image/webp;base64," -> "image/webp";default -> throw new IllegalStateException("Provider returned no inline image");};
                        String extension=switch(mime){case "image/png" -> ".png";case "image/jpeg" -> ".jpg";default -> ".webp";};
                        byte[] bytes=java.util.Base64.getDecoder().decode(output.substring(separator+1));var input=json.readTree(work.input());
                        UUID asset=assets.store("keyframe"+extension,mime,bytes);
                        if(work.step().equals("KEYFRAME")) revision=scenes.attachFrame(work.draft(),work.revision(),UUID.fromString(input.path("sceneId").asText()),UUID.fromString(input.path("sceneRevisionId").asText()),asset);
                        else {if(!java.util.Objects.equals(now.imageAssetId(),before.imageAssetId()))throw new DraftRevision.StaleRevisionException(current);revision=drafts.edit(work.draft(),current,r->new DraftRevision(UUID.randomUUID(),r.brief(),r.sources(),r.caption(),r.overlay(),asset,r.finalVideoAssetId(),r.exportAssetId(),r.finalVideoAssetId()==null && r.exportAssetId()!=null ? "STALE" : r.exportStatus())).id();}
                        jdbc.update("UPDATE studio_provider_evidence SET asset_id=? WHERE job_id=?",asset,work.id());
                    } else if(work.step().equals("STORYBOARD")) {
                        var content=json.readTree(result.output());var items=content.path("scenes");
                        if(!items.isArray() || items.isEmpty() || items.size()>10)throw new IllegalStateException("Invalid storyboard");
                        var storyboard=new java.util.ArrayList<StudioSceneStore.StoryboardScene>();
                        for(var item:items) {if(!item.path("description").isTextual() || !item.path("durationSeconds").isInt() || !item.path("overlayText").isTextual())throw new IllegalStateException("Invalid storyboard");storyboard.add(new StudioSceneStore.StoryboardScene(item.path("description").asText(),item.path("durationSeconds").asInt(),item.path("overlayText").asText()));}
                        revision=scenes.replaceStoryboard(work.draft(),work.revision(),storyboard);
                    } else {
                        var content=json.readTree(result.output());String caption=content.path("text").asText();if(caption.isBlank())throw new IllegalStateException("Empty caption");
                        if(content.path("hashtags").isArray())for(var tag:content.path("hashtags"))if(tag.isTextual()&&!tag.asText().isBlank())caption+=" "+tag.asText();
                        revision=drafts.completeCaption(work.draft(),work.revision(),caption).id();
                    }
                } catch(java.io.IOException e) {throw new IllegalStateException("Invalid provider response",e);}
                if(jdbc.update("UPDATE studio_job SET state='SUCCEEDED',result_revision_id=? WHERE id=? AND state='RUNNING'",revision,work.id())!=1)throw new IllegalStateException("Job state changed");
            });
        } catch(Exception unknown) {tx.executeWithoutResult(status->jdbc.update("UPDATE studio_job SET state='REVIEW_REQUIRED',error_code='PROVIDER_RESULT_UNCERTAIN' WHERE id=? AND state='RUNNING'",work.id()));}
    }
    private record Work(UUID id,UUID draft,UUID revision,String brand,long reserved,String prompt,String input,String step,String provider,String model) { }
}
