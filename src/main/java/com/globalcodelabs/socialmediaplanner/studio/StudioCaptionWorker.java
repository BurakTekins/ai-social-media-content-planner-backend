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

/** Processes mock-only caption work; an uncertain claim is never submitted twice. */
@Component
@ConditionalOnProperty(name={"studio.enabled","studio.generation.worker.enabled"},havingValue="true")
public class StudioCaptionWorker {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AiProviderFactory factory;
    private final AiProviderProperties properties;
    private final DraftRevisionStore drafts;
    private final ObjectMapper json;
    private final StudioSceneStore scenes;
    private final StudioAssetStore assets;
    private final StudioMockClipRenderer mockClips;

    public StudioCaptionWorker(JdbcTemplate jdbc, org.springframework.transaction.PlatformTransactionManager manager,
                               AiProviderFactory factory, AiProviderProperties properties, DraftRevisionStore drafts, ObjectMapper json, StudioSceneStore scenes, StudioAssetStore assets, StudioMockClipRenderer mockClips) {
        this.jdbc=jdbc; this.tx=new TransactionTemplate(manager); this.factory=factory; this.properties=properties; this.drafts=drafts; this.json=json; this.scenes=scenes; this.assets=assets; this.mockClips=mockClips;
    }

    @Scheduled(fixedDelayString="${studio.generation.worker.delay-ms:5000}")
    public void run() {
        if (properties.getMode()!=IntegrationMode.MOCK) return;
        var job=tx.execute(status -> {
            var ids=jdbc.query("SELECT j.id FROM studio_job j JOIN studio_quote q ON q.id=j.quote_id WHERE j.state='QUEUED' AND q.execution_mode='MOCK' AND q.step IN ('CAPTION','IMAGE','STORYBOARD','KEYFRAME','CLIP') ORDER BY j.created_at FOR UPDATE OF j SKIP LOCKED LIMIT 1",(rs,n)->rs.getObject(1,UUID.class));
            if(ids.isEmpty()) return null;
            UUID id=ids.getFirst();
            var work=jdbc.queryForObject("SELECT j.id,j.draft_id,q.revision_id,q.provider,q.model,q.prompt_snapshot,q.brand_key,j.reserved_micros,q.step,q.input::text FROM studio_job j JOIN studio_quote q ON q.id=j.quote_id WHERE j.id=?",
                    (rs,n)->new Work(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),rs.getLong(8),rs.getString(9),rs.getString(10)),id);
            jdbc.queryForObject("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",UUID.class,work.draft());
            var quoted=drafts.readRevision(work.draft(),work.revision());
            var current=drafts.read(work.draft());
            boolean frozen=jdbc.queryForObject("SELECT count(*) FROM studio_publication WHERE draft_id=?",Integer.class,work.draft())>0;
            boolean targetChanged=!current.brief().equals(quoted.brief()) || !current.sources().equals(quoted.sources()) || !current.caption().equals(quoted.caption());
            if(work.step().equals("IMAGE")) targetChanged |= !java.util.Objects.equals(current.imageAssetId(),quoted.imageAssetId());
            if(java.util.Set.of("KEYFRAME","CLIP").contains(work.step())) {
                try {
                    var input=json.readTree(work.input()); UUID scene=UUID.fromString(input.path("sceneId").asText()), version=UUID.fromString(input.path("sceneRevisionId").asText());
                    targetChanged |= jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene WHERE revision_id=? AND scene_id=? AND scene_revision_id=?",Integer.class,current.id(),scene,version)!=1;
                    if(work.step().equals("CLIP")) {
                        UUID frame=UUID.fromString(input.path("frameId").asText()), approval=UUID.fromString(input.path("approvalId").asText());
                        targetChanged |= jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene_frame f JOIN studio_frame_approval a ON a.scene_revision_id=f.scene_revision_id AND a.frame_id=f.frame_id JOIN studio_revision_scene now ON now.revision_id=f.revision_id AND now.scene_id=f.scene_id JOIN studio_revision_scene old ON old.revision_id=? AND old.scene_id=f.scene_id WHERE f.revision_id=? AND f.scene_id=? AND f.scene_revision_id=? AND f.frame_id=? AND a.id=? AND now.clip_id IS NOT DISTINCT FROM old.clip_id",Integer.class,work.revision(),current.id(),scene,version,frame,approval)!=1;
                    }
                } catch(java.io.IOException | IllegalArgumentException e) {targetChanged=true;}
            }
            if(work.prompt()==null || work.prompt().isBlank() || targetChanged || frozen) {
                String code=frozen?"PUBLICATION_FROZEN":targetChanged?"STALE_REVISION":"MISSING_SNAPSHOT";
                jdbc.update("UPDATE studio_job SET state='FAILED',error_code=? WHERE id=?",code,id);
                release(work);
                return null;
            }
            jdbc.update("UPDATE studio_job SET state='RUNNING',started_at=now() WHERE id=?",id);
            return work;
        });
        if(job==null) return;
        try {
            if(job.prompt()==null || job.prompt().isBlank()) throw new IllegalStateException("MISSING_SNAPSHOT");
            if(job.step().equals("CLIP")) {
                var input=json.readTree(job.input());
                UUID scene=UUID.fromString(input.path("sceneId").asText()),version=UUID.fromString(input.path("sceneRevisionId").asText()),frame=UUID.fromString(input.path("frameId").asText()),approval=UUID.fromString(input.path("approvalId").asText());
                var approved=tx.execute(status->scenes.approvedFrame(job.draft(),scene,version,frame,approval));
                Integer duration=jdbc.queryForObject("SELECT duration_seconds FROM studio_scene_revision WHERE id=? AND scene_id=?",Integer.class,version,scene);
                factory.resolve(job.provider()).generate(new AiGenerationRequest(job.provider(),AiCapability.VIDEO,job.prompt(),job.model(),duration));
                byte[] video=mockClips.render(approved.content(),duration);
                tx.executeWithoutResult(status->{ensureInputs(job);UUID asset=assets.store("clip.mp4","video/mp4",video);UUID revision=scenes.attachClip(job.draft(),job.revision(),scene,version,frame,approval,asset);complete(job,revision);});
                return;
            }
            var capability=java.util.Set.of("KEYFRAME","IMAGE").contains(job.step()) ? AiCapability.IMAGE : AiCapability.TEXT;
            var result=factory.resolve(job.provider()).generate(new AiGenerationRequest(job.provider(),capability,job.prompt(),job.model(),null,StudioReferenceImages.read(drafts.readRevision(job.draft(),job.revision()),assets)));
            if(java.util.Set.of("KEYFRAME","IMAGE").contains(job.step())) {
                String output=result.output(); String prefix="data:image/png;base64,";
                if(output==null || !output.startsWith(prefix) || output.length()>StudioAssetValidator.MAX_BYTES*4L/3+prefix.length()+8) throw new IllegalStateException("INVALID_FRAME");
                byte[] image=java.util.Base64.getDecoder().decode(output.substring(prefix.length()));
                var input=json.readTree(job.input());
                tx.executeWithoutResult(status->{ensureInputs(job);UUID asset=assets.store("generated.png","image/png",image); UUID revision;
                    if(job.step().equals("KEYFRAME")) revision=scenes.attachFrame(job.draft(),job.revision(),UUID.fromString(input.path("sceneId").asText()),UUID.fromString(input.path("sceneRevisionId").asText()),asset);
                    else {var current=drafts.read(job.draft());var quoted=drafts.readRevision(job.draft(),job.revision());if(!java.util.Objects.equals(current.imageAssetId(),quoted.imageAssetId()))throw new DraftRevision.StaleRevisionException(current.id());revision=drafts.edit(job.draft(),current.id(),r->new DraftRevision(UUID.randomUUID(),r.brief(),r.sources(),r.caption(),r.overlay(),asset,r.finalVideoAssetId(),r.exportAssetId(),r.finalVideoAssetId()==null && r.exportAssetId()!=null ? "STALE" : r.exportStatus())).id();}
                    complete(job,revision);});
            } else if(job.step().equals("STORYBOARD")) {
                var content=json.readTree(result.output());
                var items=content.path("scenes");
                if(!items.isArray() || items.isEmpty() || items.size()>10) throw new IllegalStateException("INVALID_STORYBOARD");
                var storyboard=new java.util.ArrayList<StudioSceneStore.StoryboardScene>();
                for(var item:items) {
                    if(!item.path("description").isTextual() || !item.path("durationSeconds").isInt() || !item.path("overlayText").isTextual()) throw new IllegalStateException("INVALID_STORYBOARD");
                    storyboard.add(new StudioSceneStore.StoryboardScene(item.path("description").asText(),item.path("durationSeconds").asInt(),item.path("overlayText").asText()));
                }
                tx.executeWithoutResult(status->{UUID revision=scenes.replaceStoryboard(job.draft(),job.revision(),storyboard); complete(job,revision);});
            } else {
                var content=json.readTree(result.output());
                String caption=content.path("text").asText();
                if(caption.isBlank()) throw new IllegalStateException("EMPTY_CAPTION");
                if(content.path("hashtags").isArray()) for(var tag:content.path("hashtags")) if(tag.isTextual() && !tag.asText().isBlank()) caption += " " + tag.asText();
                String finalCaption=caption;
                tx.executeWithoutResult(status -> {var revision=drafts.completeCaption(job.draft(),job.revision(),finalCaption); complete(job,revision.id());});
            }
        } catch(Exception failure) {
            tx.executeWithoutResult(status -> {
                int changed=jdbc.update("UPDATE studio_job SET state='FAILED',error_code=? WHERE id=? AND state='RUNNING'",failure instanceof DraftRevision.StaleRevisionException ? "STALE_REVISION" : failure instanceof DraftRevisionStore.PublicationFrozenException ? "PUBLICATION_FROZEN" : "MOCK_GENERATION_FAILED",job.id());
                if(changed==1) release(job);
            });
        }
    }
    @Scheduled(fixedDelayString="${studio.generation.recovery.delay-ms:60000}")
    public void markUncertain() {
        // A crashed process may have submitted a request. Never automatically submit it again.
        jdbc.update("UPDATE studio_job SET state='REVIEW_REQUIRED',error_code='WORKER_INTERRUPTED' WHERE state='RUNNING' AND quote_id IS NOT NULL AND started_at < now() - interval '1 hour'");
    }
    private void ensureInputs(Work job) {
        jdbc.queryForObject("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",UUID.class,job.draft());
        var quoted=drafts.readRevision(job.draft(),job.revision()); var current=drafts.read(job.draft());
        if(!current.brief().equals(quoted.brief()) || !current.sources().equals(quoted.sources()) || !current.caption().equals(quoted.caption())) throw new DraftRevision.StaleRevisionException(current.id());
    }
    private void complete(Work job,UUID revision) {
        if(jdbc.update("UPDATE studio_job SET state='SUCCEEDED',result_revision_id=? WHERE id=? AND state='RUNNING'",revision,job.id())!=1) throw new IllegalStateException("Job is no longer running");
        release(job);
    }
    private void release(Work job) {
        if(jdbc.update("UPDATE studio_budget SET reserved_micros=reserved_micros-? WHERE brand_key=? AND reserved_micros>=?",job.amount(),job.brand(),job.amount())!=1)
            throw new IllegalStateException("Budget reservation missing");
    }
    private record Work(UUID id, UUID draft, UUID revision, String provider, String model, String prompt, String brand, long amount, String step, String input) { }
}
