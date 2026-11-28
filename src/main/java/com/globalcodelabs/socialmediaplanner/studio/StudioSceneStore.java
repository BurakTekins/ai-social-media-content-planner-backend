package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

/** Persists scene snapshots and binds clip provenance to an approved frame. */
@Service
public class StudioSceneStore {
    private final JdbcTemplate jdbc; private final ObjectMapper json; private final StudioIdempotency idempotency;
    private final DraftRevisionStore drafts; private final StudioAssetStore assets;
    public StudioSceneStore(JdbcTemplate jdbc,ObjectMapper json,StudioIdempotency idempotency,DraftRevisionStore drafts,StudioAssetStore assets) {
        this.jdbc=jdbc;this.json=json;this.idempotency=idempotency;this.drafts=drafts;this.assets=assets;
    }

    @Transactional(readOnly=true)
    public ArrayNode list(UUID draftId,UUID revisionId) {
        var result=json.createArrayNode();
        var rows=jdbc.query("SELECT l.scene_id,l.scene_revision_id,s.description,s.duration_seconds,l.overlay_text,c.asset_id FROM studio_revision_scene l JOIN studio_scene_revision s ON s.id=l.scene_revision_id LEFT JOIN studio_scene_clip c ON c.id=l.clip_id WHERE l.draft_id=? AND l.revision_id=? ORDER BY l.position",
                (rs,n)->new SceneRow(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getInt(4),rs.getString(5),rs.getObject(6,UUID.class)),draftId,revisionId);
        for(var row:rows) {
            var scene=result.addObject().put("id",row.scene().toString()).put("sceneRevisionId",row.sceneRevision().toString()).put("description",row.description()).put("durationSeconds",row.duration()).put("overlayText",row.overlay());
            var frames=scene.putArray("frames");
            jdbc.query("SELECT f.id,f.asset_id,a.id FROM studio_revision_scene_frame x JOIN studio_scene_frame f ON f.id=x.frame_id LEFT JOIN studio_frame_approval a ON a.scene_revision_id=f.scene_revision_id AND a.frame_id=f.id WHERE x.revision_id=? AND x.scene_id=? ORDER BY f.created_at,f.id",
                    rs->{var frame=frames.addObject().put("id",rs.getObject(1,UUID.class).toString()).put("assetId",rs.getObject(2,UUID.class).toString());UUID approval=rs.getObject(3,UUID.class);if(approval!=null)frame.put("approvalId",approval.toString());},revisionId,row.scene());
            if(row.clipAsset()!=null) scene.put("clipAssetId",row.clipAsset().toString());
        }
        return result;
    }

    @Transactional
    public JsonNode approve(UUID draftId,String key,JsonNode input) {
        if(!input.isObject() || input.size()!=3 || !input.path("sceneId").isTextual() || !input.path("sceneRevisionId").isTextual() || !input.path("frameId").isTextual()) throw new IllegalArgumentException("Scene, scene revision and frame are required");
        UUID scene=UUID.fromString(input.path("sceneId").asText()); UUID version=UUID.fromString(input.path("sceneRevisionId").asText()); UUID frame=UUID.fromString(input.path("frameId").asText());
        return idempotency.executeJson("operator","approveFrame:"+draftId,key,input,()->{
            UUID revision=lockCurrent(draftId);
            if(jdbc.queryForObject("SELECT count(*) FROM studio_publication WHERE draft_id=?",Integer.class,draftId)>0) throw new DraftRevisionStore.PublicationFrozenException();
            int matches=jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene_frame x WHERE x.revision_id=? AND x.scene_id=? AND x.scene_revision_id=? AND x.frame_id=?",Integer.class,revision,scene,version,frame);
            if(matches!=1) throw new SceneException("FRAME_NOT_FOUND");
            UUID approval=UUID.randomUUID();
            jdbc.update("INSERT INTO studio_frame_approval(id,scene_revision_id,frame_id) VALUES (?,?,?) ON CONFLICT (scene_revision_id,frame_id) DO NOTHING",approval,version,frame);
            approval=jdbc.queryForObject("SELECT id FROM studio_frame_approval WHERE scene_revision_id=? AND frame_id=?",UUID.class,version,frame);
            return json.createObjectNode().put("approvalId",approval.toString()).put("sceneRevisionId",version.toString()).put("frameId",frame.toString());
        });
    }

    /** Called only by a completed storyboard job, never by the browser. */
    @Transactional
    public UUID replaceStoryboard(UUID draftId,UUID expectedRevision,List<StoryboardScene> scenes) {
        if(scenes==null || scenes.isEmpty() || scenes.size()>20) throw new IllegalArgumentException("Invalid storyboard size");
        for(var scene:scenes) if(scene==null || scene.description()==null || scene.description().isBlank() || scene.durationSeconds()<1 || scene.durationSeconds()>60 || scene.overlayText()==null || scene.overlayText().length()>1000) throw new IllegalArgumentException("Invalid storyboard scene");
        var next=drafts.edit(draftId,expectedRevision,current->sceneChange(current));
        jdbc.update("DELETE FROM studio_revision_scene WHERE revision_id=?",next.id());
        for(int i=0;i<scenes.size();i++) {
            var scene=scenes.get(i);UUID id=UUID.randomUUID();UUID version=UUID.randomUUID();
            jdbc.update("INSERT INTO studio_scene(id,draft_id) VALUES (?,?)",id,draftId);
            jdbc.update("INSERT INTO studio_scene_revision(id,scene_id,description,duration_seconds) VALUES (?,?,?,?)",version,id,scene.description(),scene.durationSeconds());
            jdbc.update("INSERT INTO studio_revision_scene(draft_id,revision_id,scene_id,scene_revision_id,position,overlay_text) VALUES (?,?,?,?,?,?)",draftId,next.id(),id,version,i,scene.overlayText());
        }
        return next.id();
    }

    /** Returns the image bytes only when this exact frame remains approved in the current scene. */
    @Transactional
    public StudioAssetStore.Asset approvedFrame(UUID draftId,UUID sceneId,UUID sceneRevisionId,UUID frameId,UUID approvalId) {
        UUID current=lockCurrent(draftId);
        var ids=jdbc.query("SELECT f.asset_id FROM studio_revision_scene_frame x JOIN studio_scene_frame f ON f.id=x.frame_id JOIN studio_frame_approval a ON a.scene_revision_id=x.scene_revision_id AND a.frame_id=x.frame_id WHERE x.revision_id=? AND x.scene_id=? AND x.scene_revision_id=? AND x.frame_id=? AND a.id=?",
                (rs,n)->rs.getObject(1,UUID.class),current,sceneId,sceneRevisionId,frameId,approvalId);
        if(ids.size()!=1) throw new SceneException("FRAME_NOT_APPROVED");
        var asset=assets.read(ids.getFirst());if(!asset.mimeType().startsWith("image/")) throw new SceneException("FRAME_NOT_APPROVED");return asset;
    }

    /** Attaches a newly generated keyframe to one scene in a new immutable draft revision. */
    @Transactional
    public UUID attachFrame(UUID draftId,UUID expectedRevision,UUID sceneId,UUID sceneRevisionId,UUID assetId) {
        if(!assets.read(assetId).mimeType().startsWith("image/")) throw new IllegalArgumentException("Keyframe must be an image");
        UUID currentRevision=lockCurrent(draftId);
        int original=jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene WHERE draft_id=? AND revision_id=? AND scene_id=? AND scene_revision_id=?",Integer.class,draftId,expectedRevision,sceneId,sceneRevisionId);
        if(original!=1) throw new SceneException("STALE_SCENE");
        var next=drafts.edit(draftId,currentRevision,current->sceneChange(current));
        int found=jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene WHERE draft_id=? AND revision_id=? AND scene_id=? AND scene_revision_id=?",Integer.class,draftId,next.id(),sceneId,sceneRevisionId);
        if(found!=1) throw new SceneException("STALE_SCENE");
        UUID frame=UUID.randomUUID();
        jdbc.update("INSERT INTO studio_scene_frame(id,scene_revision_id,asset_id) VALUES (?,?,?)",frame,sceneRevisionId,assetId);
        jdbc.update("INSERT INTO studio_revision_scene_frame(revision_id,scene_id,scene_revision_id,frame_id) VALUES (?,?,?,?)",next.id(),sceneId,sceneRevisionId,frame);
        return next.id();
    }

    /** Associates a completed clip only with the exact frame and approval used to generate it. */
    @Transactional
    public UUID attachClip(UUID draftId,UUID expectedRevision,UUID sceneId,UUID sceneRevisionId,UUID frameId,UUID approvalId,UUID clipAssetId) {
        if(!assets.read(clipAssetId).mimeType().equals("video/mp4")) throw new IllegalArgumentException("Clip must be MP4");
        UUID current=lockCurrent(draftId);
        int original=jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene_frame WHERE revision_id=? AND scene_id=? AND scene_revision_id=? AND frame_id=?",Integer.class,expectedRevision,sceneId,sceneRevisionId,frameId);
        if(original!=1) throw new SceneException("STALE_SCENE");
        approvedFrame(draftId,sceneId,sceneRevisionId,frameId,approvalId);
        int unchanged=jdbc.queryForObject("SELECT count(*) FROM studio_revision_scene old JOIN studio_revision_scene now ON now.scene_id=old.scene_id AND now.scene_revision_id=old.scene_revision_id WHERE old.draft_id=? AND old.revision_id=? AND now.revision_id=? AND old.scene_id=? AND old.clip_id IS NOT DISTINCT FROM now.clip_id",Integer.class,draftId,expectedRevision,current,sceneId);
        if(unchanged!=1) throw new SceneException("STALE_SCENE");
        var next=drafts.edit(draftId,current,previous->sceneChange(previous));
        UUID clip=UUID.randomUUID();
        jdbc.update("INSERT INTO studio_scene_clip(id,scene_revision_id,frame_id,approval_id,asset_id) VALUES (?,?,?,?,?)",clip,sceneRevisionId,frameId,approvalId,clipAssetId);
        int updated=jdbc.update("UPDATE studio_revision_scene SET clip_id=? WHERE revision_id=? AND scene_id=? AND scene_revision_id=?",clip,next.id(),sceneId,sceneRevisionId);
        if(updated!=1) throw new SceneException("STALE_SCENE");
        return next.id();
    }

    /** Edits only the addressed scenes on the newly created draft snapshot. */
    @Transactional
    public void editScenes(UUID draftId,UUID revisionId,JsonNode edits) {
        if(!edits.isArray() || edits.isEmpty() || edits.size()>20) throw new IllegalArgumentException("Invalid scene edits");
        var seen=new java.util.HashSet<UUID>();
        for(var edit:edits) {
            if(!edit.isObject() || edit.size()<3 || !edit.path("id").isTextual() || !edit.path("sceneRevisionId").isTextual()) throw new IllegalArgumentException("Invalid scene edit");
            edit.fieldNames().forEachRemaining(field->{if(!java.util.Set.of("id","sceneRevisionId","description","durationSeconds","overlayText").contains(field)) throw new IllegalArgumentException("Invalid scene field");});
            UUID id=UUID.fromString(edit.path("id").asText()), version=UUID.fromString(edit.path("sceneRevisionId").asText());
            if(!seen.add(id)) throw new IllegalArgumentException("Duplicate scene edit");
            var rows=jdbc.query("SELECT s.description,s.duration_seconds,l.overlay_text FROM studio_revision_scene l JOIN studio_scene_revision s ON s.id=l.scene_revision_id WHERE l.draft_id=? AND l.revision_id=? AND l.scene_id=? AND l.scene_revision_id=?",(rs,n)->new StoryboardScene(rs.getString(1),rs.getInt(2),rs.getString(3)),draftId,revisionId,id,version);
            if(rows.size()!=1) throw new SceneException("STALE_SCENE");
            var old=rows.getFirst(); String description=old.description(), overlay=old.overlayText(); int duration=old.durationSeconds();
            if(edit.has("description")) {if(!edit.get("description").isTextual() || edit.get("description").asText().isBlank()) throw new IllegalArgumentException("Invalid description"); description=edit.get("description").asText();}
            if(edit.has("durationSeconds")) {if(!edit.get("durationSeconds").isInt() || edit.get("durationSeconds").asInt()<1 || edit.get("durationSeconds").asInt()>60) throw new IllegalArgumentException("Invalid duration");duration=edit.get("durationSeconds").asInt();}
            if(edit.has("overlayText")) {if(!edit.get("overlayText").isTextual() || edit.get("overlayText").asText().length()>1000) throw new IllegalArgumentException("Invalid overlay");overlay=edit.get("overlayText").asText();}
            if(!description.equals(old.description()) || duration!=old.durationSeconds()) {
                UUID next=UUID.randomUUID();
                jdbc.update("INSERT INTO studio_scene_revision(id,scene_id,description,duration_seconds) VALUES (?,?,?,?)",next,id,description,duration);
                jdbc.update("DELETE FROM studio_revision_scene_frame WHERE revision_id=? AND scene_id=?",revisionId,id);
                jdbc.update("UPDATE studio_revision_scene SET scene_revision_id=?,clip_id=NULL,overlay_text=? WHERE revision_id=? AND scene_id=?",next,overlay,revisionId,id);
            } else jdbc.update("UPDATE studio_revision_scene SET overlay_text=? WHERE revision_id=? AND scene_id=?",overlay,revisionId,id);
        }
    }

    /** The caller has already created a new draft revision; only its scene order is changed. */
    @Transactional
    public void reorder(UUID draftId,UUID revisionId,JsonNode order) {
        if(!order.isArray() || order.size()>20) throw new IllegalArgumentException("Invalid scene order");
        var existing=jdbc.query("SELECT scene_id FROM studio_revision_scene WHERE draft_id=? AND revision_id=?",(rs,n)->rs.getObject(1,UUID.class),draftId,revisionId);
        if(order.size()!=existing.size()) throw new IllegalArgumentException("Scene order must contain every scene exactly once");
        var remaining=new java.util.HashSet<>(existing);var ids=new java.util.ArrayList<UUID>();
        for(var value:order) {if(!value.isTextual()) throw new IllegalArgumentException("Invalid scene ID");UUID id=UUID.fromString(value.asText());if(!remaining.remove(id))throw new IllegalArgumentException("Scene order must contain every scene exactly once");ids.add(id);}
        if(!remaining.isEmpty())throw new IllegalArgumentException("Scene order must contain every scene exactly once");
        for(int position=0;position<ids.size();position++) jdbc.update("UPDATE studio_revision_scene SET position=? WHERE draft_id=? AND revision_id=? AND scene_id=?",position,draftId,revisionId,ids.get(position));
    }

    private UUID lockCurrent(UUID draftId) {
        var rows=jdbc.query("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",(rs,n)->rs.getObject(1,UUID.class),draftId);
        if(rows.isEmpty()) throw new NoSuchElementException("Draft not found");return rows.getFirst();
    }
    private record SceneRow(UUID scene,UUID sceneRevision,String description,int duration,String overlay,UUID clipAsset) { }
    public record StoryboardScene(String description,int durationSeconds,String overlayText) { }
    public static final class SceneException extends RuntimeException {public SceneException(String code){super(code);} }
    private DraftRevision sceneChange(DraftRevision revision) {
        String status=revision.finalVideoAssetId()==null && revision.exportAssetId()!=null ? "STALE" : revision.exportStatus();
        return new DraftRevision(UUID.randomUUID(),revision.brief(),revision.sources(),revision.caption(),revision.overlay(),revision.imageAssetId(),revision.finalVideoAssetId(),revision.exportAssetId(),status);
    }
}
