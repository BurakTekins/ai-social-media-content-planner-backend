package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;

/** Queues an immutable scene snapshot and renders it without a paid provider. */
@Service
@ConditionalOnProperty(name={"studio.enabled","studio.video.enabled"},havingValue="true")
public class StudioExportWorker {
    private final JdbcTemplate jdbc; private final StudioIdempotency keys; private final StudioJobStore jobs;
    private final DraftRevisionStore drafts; private final StudioAssetStore assets; private final StudioFfmpegRenderer renderer; private final StudioPngRenderer png;
    private final TransactionTemplate tx;
    public StudioExportWorker(JdbcTemplate jdbc,StudioIdempotency keys,StudioJobStore jobs,DraftRevisionStore drafts,StudioAssetStore assets,StudioFfmpegRenderer renderer,StudioPngRenderer png,org.springframework.transaction.PlatformTransactionManager manager) {
        this.jdbc=jdbc;this.keys=keys;this.jobs=jobs;this.drafts=drafts;this.assets=assets;this.renderer=renderer;this.png=png;this.tx=new TransactionTemplate(manager);
    }
    @Transactional
    public JsonNode enqueue(UUID draft,String key,JsonNode input) {
        if(!input.isObject() || input.size()!=2 || !input.path("revisionId").isTextual() || !java.util.Set.of("MP4_9_16","PNG").contains(input.path("format").asText())) throw new IllegalArgumentException("A revision and MP4_9_16 format are required");
        UUID revision=UUID.fromString(input.path("revisionId").asText()); String format=input.path("format").asText();
        return keys.executeJson("operator","renderDraft:"+draft,key,input,()->{
            var ids=jdbc.query("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",(rs,n)->rs.getObject(1,UUID.class),draft);
            if(ids.isEmpty()) throw new java.util.NoSuchElementException("Draft not found");
            if(!ids.getFirst().equals(revision)) throw new DraftRevision.StaleRevisionException(ids.getFirst());
            if(jdbc.queryForObject("SELECT count(*) FROM studio_publication WHERE draft_id=?",Integer.class,draft)>0) throw new DraftRevisionStore.PublicationFrozenException();
            if(format.equals("PNG") && drafts.readRevision(draft,revision).imageAssetId()==null) throw new StudioSceneStore.SceneException("IMAGE_REQUIRED");
            var counts=jdbc.queryForMap("SELECT count(*) AS total,count(clip_id) AS clips FROM studio_revision_scene WHERE draft_id=? AND revision_id=?",draft,revision);
            long total=((Number)counts.get("total")).longValue(), clips=((Number)counts.get("clips")).longValue();
            if(format.equals("MP4_9_16") && (total<1 || total>10 || total!=clips)) throw new StudioSceneStore.SceneException("INCOMPLETE_EXPORT");
            UUID id=UUID.randomUUID();
            jdbc.update("INSERT INTO studio_job(id,draft_id,state,reserved_micros) VALUES (?,?,'QUEUED',0)",id,draft);
            jdbc.update("INSERT INTO studio_export_job(job_id,draft_id,revision_id,format) VALUES (?,?,?,?)",id,draft,revision,format);
            return jobs.read(id);
        });
    }
    @Scheduled(fixedDelayString="${studio.video.worker.delay-ms:5000}")
    public void run() {
        var work=tx.execute(status->{
            var rows=jdbc.query("SELECT j.id,e.draft_id,e.revision_id,e.format FROM studio_job j JOIN studio_export_job e ON e.job_id=j.id WHERE j.state='QUEUED' ORDER BY j.created_at FOR UPDATE OF j SKIP LOCKED LIMIT 1",(rs,n)->new Work(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4)));
            if(rows.isEmpty()) return null;
            var w=rows.getFirst(); jdbc.update("UPDATE studio_job SET state='RUNNING',started_at=now() WHERE id=?",w.id()); return w;
        });
        if(work==null)return;
        try {
            byte[] output;
            if(work.format().equals("PNG")) {var revision=drafts.readRevision(work.draft(),work.revision());output=png.render(revision.imageAssetId(),revision.overlay());}
            else {var clips=jdbc.query("SELECT a.content,l.overlay_text FROM studio_revision_scene l JOIN studio_scene_clip c ON c.id=l.clip_id JOIN studio_asset a ON a.id=c.asset_id WHERE l.draft_id=? AND l.revision_id=? ORDER BY l.position",(rs,n)->new StudioFfmpegRenderer.Clip(rs.getBytes(1),rs.getString(2)),work.draft(),work.revision());output=renderer.render(clips);}
            tx.executeWithoutResult(status->{
                UUID asset=assets.store(work.format().equals("PNG")?"export.png":"export.mp4",work.format().equals("PNG")?"image/png":"video/mp4",output);
                var next=drafts.edit(work.draft(),work.revision(),previous->new DraftRevision(UUID.randomUUID(),previous.brief(),previous.sources(),previous.caption(),previous.overlay(),previous.imageAssetId(),null,asset,"READY"));
                if(jdbc.update("UPDATE studio_job SET state='SUCCEEDED',result_revision_id=? WHERE id=? AND state='RUNNING'",next.id(),work.id())!=1) throw new IllegalStateException("Job is no longer running");
            });
        } catch(Exception e) {
            String code=e instanceof DraftRevision.StaleRevisionException?"STALE_REVISION":e instanceof DraftRevisionStore.PublicationFrozenException?"PUBLICATION_FROZEN":"RENDER_FAILED";
            tx.executeWithoutResult(status->jdbc.update("UPDATE studio_job SET state='FAILED',error_code=? WHERE id=? AND state='RUNNING'",code,work.id()));
        }
    }
    private record Work(UUID id,UUID draft,UUID revision,String format) { }
}
