package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;

/** One committed claim makes at most one live provider submission. */
@Component
@ConditionalOnProperty(name={"studio.enabled","studio.generation.worker.enabled","studio.generation.live.enabled"},havingValue="true")
public class StudioLiveClipWorker {
    private final JdbcTemplate jdbc; private final TransactionTemplate tx; private final AiProviderProperties properties;
    private final DraftRevisionStore drafts; private final StudioSceneStore scenes; private final StudioAssetStore assets;
    private final StudioGeminiFrameVideoClient provider; private final ObjectMapper json;
    public StudioLiveClipWorker(JdbcTemplate jdbc,org.springframework.transaction.PlatformTransactionManager manager,AiProviderProperties properties,
            DraftRevisionStore drafts,StudioSceneStore scenes,StudioAssetStore assets,StudioGeminiFrameVideoClient provider,ObjectMapper json) {
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.properties=properties;this.drafts=drafts;this.scenes=scenes;this.assets=assets;this.provider=provider;this.json=json;
    }
    @Scheduled(fixedDelayString="${studio.generation.worker.delay-ms:5000}")
    public void run() {
        if(properties.getMode()!=IntegrationMode.REAL)return;
        Work work=tx.execute(status->{
            var rows=jdbc.query("SELECT j.id,j.draft_id,q.revision_id,q.brand_key,j.reserved_micros,q.prompt_snapshot,q.input::text FROM studio_job j JOIN studio_quote q ON q.id=j.quote_id WHERE j.state='QUEUED' AND q.execution_mode='REAL' AND q.step='CLIP' AND q.provider='gemini' AND q.model='gemini-omni-1.2-flash' ORDER BY j.created_at FOR UPDATE OF j SKIP LOCKED LIMIT 1",
                    (rs,n)->new Raw(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getLong(5),rs.getString(6),rs.getString(7)));
            if(rows.isEmpty())return null;
            Raw row=rows.getFirst();
            UUID current=jdbc.queryForObject("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",UUID.class,row.draft());
            jdbc.queryForObject("SELECT brand_key FROM studio_budget WHERE brand_key=? FOR UPDATE",String.class,row.brand());
            if(jdbc.queryForObject("SELECT count(*) FROM studio_provider_evidence e JOIN studio_job j ON j.id=e.job_id JOIN studio_quote q ON q.id=j.quote_id WHERE q.brand_key=? AND e.reconciled_at IS NULL AND j.state IN ('RUNNING','REVIEW_REQUIRED')",Integer.class,row.brand())>0) return null;
            try {
                var input=json.readTree(row.input()); UUID scene=UUID.fromString(input.path("sceneId").asText()),version=UUID.fromString(input.path("sceneRevisionId").asText()),frame=UUID.fromString(input.path("frameId").asText()),approval=UUID.fromString(input.path("approvalId").asText());
                var quoted=drafts.readRevision(row.draft(),row.revision()); var now=drafts.read(row.draft());
                if(!now.brief().equals(quoted.brief()) || !now.sources().equals(quoted.sources()) || !now.caption().equals(quoted.caption()) || jdbc.queryForObject("SELECT count(*) FROM studio_publication WHERE draft_id=?",Integer.class,row.draft())>0) throw new IllegalStateException("STALE_REVISION");
                int unchanged=jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene old JOIN studio_revision_scene cur ON cur.scene_id=old.scene_id AND cur.scene_revision_id=old.scene_revision_id WHERE old.draft_id=? AND old.revision_id=? AND cur.revision_id=? AND old.scene_id=? AND old.clip_id IS NOT DISTINCT FROM cur.clip_id",Integer.class,row.draft(),row.revision(),current,scene);
                if(unchanged!=1) throw new IllegalStateException("STALE_SCENE");
                var imageIds=jdbc.query("SELECT f.asset_id FROM studio_revision_scene_frame x JOIN studio_scene_frame f ON f.id=x.frame_id JOIN studio_frame_approval a ON a.scene_revision_id=x.scene_revision_id AND a.frame_id=x.frame_id WHERE x.revision_id=? AND x.scene_id=? AND x.scene_revision_id=? AND x.frame_id=? AND a.id=?",(rs,n)->rs.getObject(1,UUID.class),current,scene,version,frame,approval);
                if(imageIds.size()!=1) throw new IllegalStateException("FRAME_NOT_APPROVED");
                var image=assets.read(imageIds.getFirst());
                if(!java.util.Set.of("image/png","image/jpeg","image/webp").contains(image.mimeType()))throw new IllegalStateException("INVALID_FRAME");
                int duration=jdbc.queryForObject("SELECT duration_seconds FROM studio_scene_revision WHERE id=? AND scene_id=?",Integer.class,version,scene);
                if(duration<3 || duration>15 || row.prompt()==null || row.prompt().isBlank()) throw new IllegalStateException("INVALID_SNAPSHOT");
                jdbc.update("INSERT INTO studio_provider_evidence(job_id) VALUES (?)",row.id());
                jdbc.update("UPDATE studio_job SET state='RUNNING',started_at=now() WHERE id=?",row.id());
                return new Work(row,scene,version,frame,approval,duration,image);
            } catch(Exception invalid) {
                jdbc.update("UPDATE studio_job SET state='FAILED',error_code='STALE_OR_INVALID_INPUT' WHERE id=?",row.id());
                if(jdbc.update("UPDATE studio_budget SET reserved_micros=reserved_micros-? WHERE brand_key=? AND reserved_micros>=?",row.reserved(),row.brand(),row.reserved())!=1) throw new IllegalStateException("Reservation missing");
                return null;
            }
        });
        if(work==null)return;
        try {
            var response=provider.generate("gemini-omni-1.2-flash",work.raw().prompt(),work.duration(),work.image().mimeType(),work.image().content());
            tx.executeWithoutResult(status->jdbc.update("UPDATE studio_provider_evidence SET interaction_id=?,usage=CAST(? AS jsonb),file_id=? WHERE job_id=?",response.interactionId(),response.usage().toString(),response.fileId(),work.raw().id()));
            byte[] video=response.bytes();
            if(video==null && response.fileId()!=null) video=provider.download(response.fileId());
            if(video==null) {markReview(work,"PROVIDER_OUTPUT_UNAVAILABLE");return;}
            byte[] completedVideo=video;
            tx.executeWithoutResult(status->{
                UUID current=jdbc.queryForObject("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",UUID.class,work.raw().draft());
                var currentJob=jdbc.queryForObject("SELECT state FROM studio_job WHERE id=? FOR UPDATE",String.class,work.raw().id());
                if(!"RUNNING".equals(currentJob)) return;
                var before=drafts.readRevision(work.raw().draft(),work.raw().revision());var now=drafts.read(work.raw().draft());
                if(!now.brief().equals(before.brief()) || !now.sources().equals(before.sources()) || !now.caption().equals(before.caption())) throw new DraftRevision.StaleRevisionException(current);
                UUID asset=assets.store("provider-clip.mp4","video/mp4",completedVideo);
                UUID revision=scenes.attachClip(work.raw().draft(),work.raw().revision(),work.scene(),work.version(),work.frame(),work.approval(),asset);
                jdbc.update("UPDATE studio_provider_evidence SET asset_id=? WHERE job_id=?",asset,work.raw().id());
                if(jdbc.update("UPDATE studio_job SET state='SUCCEEDED',result_revision_id=? WHERE id=? AND state='RUNNING'",revision,work.raw().id())!=1) throw new IllegalStateException("Job state changed");
                // Keep the reservation until actual billing evidence is reconciled.
            });
        } catch(Exception unknown) {markReview(work,"PROVIDER_RESULT_UNCERTAIN");}
    }
    /** Retries only a recorded file download; never repeats the paid generation request. */
    @Scheduled(fixedDelayString="${studio.generation.recovery.delay-ms:60000}")
    public void recoverDownload() {
        if(properties.getMode()!=IntegrationMode.REAL)return;
        var rows=jdbc.query("SELECT j.id,j.draft_id,q.revision_id,q.input::text,e.file_id FROM studio_provider_evidence e JOIN studio_job j ON j.id=e.job_id JOIN studio_quote q ON q.id=j.quote_id WHERE j.state='REVIEW_REQUIRED' AND q.step='CLIP' AND e.file_id IS NOT NULL AND e.asset_id IS NULL AND (e.download_attempted_at IS NULL OR e.download_attempted_at < now()-interval '15 minutes') ORDER BY j.created_at LIMIT 1",(rs,n)->new Recovery(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5)));
        if(rows.isEmpty())return;var recovery=rows.getFirst();
        if(jdbc.update("UPDATE studio_provider_evidence SET download_attempted_at=now() WHERE job_id=? AND asset_id IS NULL AND (download_attempted_at IS NULL OR download_attempted_at<now()-interval '15 minutes')",recovery.id())!=1)return;
        try {
            byte[] bytes=provider.download(recovery.fileId());var input=json.readTree(recovery.input());
            UUID scene=UUID.fromString(input.path("sceneId").asText()),version=UUID.fromString(input.path("sceneRevisionId").asText()),frame=UUID.fromString(input.path("frameId").asText()),approval=UUID.fromString(input.path("approvalId").asText());
            tx.executeWithoutResult(status->{
                UUID current=jdbc.queryForObject("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",UUID.class,recovery.draft());
                String state=jdbc.queryForObject("SELECT state FROM studio_job WHERE id=? FOR UPDATE",String.class,recovery.id());if(!"REVIEW_REQUIRED".equals(state))return;
                var before=drafts.readRevision(recovery.draft(),recovery.revision());var now=drafts.read(recovery.draft());
                if(!now.brief().equals(before.brief()) || !now.sources().equals(before.sources()) || !now.caption().equals(before.caption()))throw new DraftRevision.StaleRevisionException(current);
                UUID asset=assets.store("provider-clip.mp4","video/mp4",bytes);
                UUID revision=scenes.attachClip(recovery.draft(),recovery.revision(),scene,version,frame,approval,asset);
                jdbc.update("UPDATE studio_provider_evidence SET asset_id=? WHERE job_id=?",asset,recovery.id());
                jdbc.update("UPDATE studio_job SET state='SUCCEEDED',result_revision_id=?,error_code=NULL WHERE id=? AND state='REVIEW_REQUIRED'",revision,recovery.id());
            });
        } catch(Exception ignored) { /* Retain REVIEW_REQUIRED; only GET may be retried. */ }
    }
    private record Recovery(UUID id,UUID draft,UUID revision,String input,String fileId) { }
    private void markReview(Work work,String code) {
        tx.executeWithoutResult(status->jdbc.update("UPDATE studio_job SET state='REVIEW_REQUIRED',error_code=? WHERE id=? AND state='RUNNING'",code,work.raw().id()));
    }
    private record Raw(UUID id,UUID draft,UUID revision,String brand,long reserved,String prompt,String input) { }
    private record Work(Raw raw,UUID scene,UUID version,UUID frame,UUID approval,int duration,StudioAssetStore.Asset image) { }
}
