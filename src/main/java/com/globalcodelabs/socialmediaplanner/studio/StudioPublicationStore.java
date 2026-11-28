package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.domain.enums.ContentType;
import com.globalcodelabs.socialmediaplanner.domain.enums.MediaType;
import com.globalcodelabs.socialmediaplanner.domain.enums.Platform;
import com.globalcodelabs.socialmediaplanner.domain.model.Content;
import com.globalcodelabs.socialmediaplanner.domain.repository.ContentRepository;
import com.globalcodelabs.socialmediaplanner.infrastructure.storage.LocalMediaStorage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URI;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;

@Service
public class StudioPublicationStore {
    private final JdbcTemplate jdbc; private final ObjectMapper json; private final StudioIdempotency idempotency;
    private final StudioReviewStore reviews; private final StudioAssetStore assets; private final LocalMediaStorage media; private final ContentRepository contents; private final StudioPublicationGuard guard;
    public StudioPublicationStore(JdbcTemplate jdbc,ObjectMapper json,StudioIdempotency idempotency,StudioReviewStore reviews,
                                  StudioAssetStore assets,LocalMediaStorage media,ContentRepository contents,StudioPublicationGuard guard) {
        this.jdbc=jdbc;this.json=json;this.idempotency=idempotency;this.reviews=reviews;this.assets=assets;this.media=media;this.contents=contents;this.guard=guard;
    }
    @Transactional
    public JsonNode publish(UUID draftId,String key,JsonNode input) {
        if(!input.isObject() || !input.path("revisionId").isTextual() || !input.path("mode").isTextual()) throw new IllegalArgumentException("revisionId and mode are required");
        String mode=input.path("mode").asText();
        Set<String> fields=switch(mode){case "NOW" -> Set.of("revisionId","mode");case "SCHEDULE" -> Set.of("revisionId","mode","scheduledAt");case "MANUAL" -> Set.of("revisionId","mode","permalink","publishedAt");default -> throw new IllegalArgumentException("Unsupported publication mode");};
        if(input.size()!=fields.size()) throw new IllegalArgumentException("Invalid publication fields");
        input.fieldNames().forEachRemaining(name->{if(!fields.contains(name)) throw new IllegalArgumentException("Invalid publication field");});
        UUID revision=UUID.fromString(input.path("revisionId").asText());
        return idempotency.executeJson("operator","publish:"+draftId,key,input,()->{
            var approval=reviews.approved(draftId,revision);
            if(approval.assetId()==null) throw new PublicationException("MEDIA_REQUIRED");
            if(approval.caption().isBlank() || !approval.caption().equals(approval.caption().trim())) throw new PublicationException("CAPTION_NOT_PUBLISHABLE");
            if(jdbc.queryForObject("SELECT count(*) FROM studio_publication WHERE draft_id=?",Integer.class,draftId)>0) throw new PublicationException("PUBLICATION_EXISTS");
            String permalink=null; OffsetDateTime when=null;
            if(mode.equals("MANUAL")) {permalink=normalizePermalink(input.path("permalink").asText()); when=parseTime(input.path("publishedAt").asText()); if(when.isAfter(OffsetDateTime.now(ZoneOffset.UTC))) throw new IllegalArgumentException("Publication time cannot be in the future");}
            if(mode.equals("SCHEDULE")) when=parseTime(input.path("scheduledAt").asText());
            if(!mode.equals("MANUAL")) {
                guard.requirePublicOrigin();
                int valid=jdbc.queryForObject("SELECT count(*) FROM api_credential WHERE credential_type='SOCIAL_PLATFORM' AND provider_name='instagram' AND is_active=true AND account_identifier=? AND (expires_at IS NULL OR expires_at>now())",Integer.class,approval.account());
                if(valid!=1) throw new PublicationException("PUBLISH_CREDENTIAL_REQUIRED");
            }
            var asset=assets.read(approval.assetId());
            MediaType type=asset.mimeType().startsWith("image/") ? MediaType.IMAGE : asset.mimeType().equals("video/mp4") ? MediaType.VIDEO : null;
            if(type==null) throw new PublicationException("MEDIA_REQUIRED");
            var saved=media.store(type,asset.mimeType(),asset.content());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void afterCompletion(int status){if(status!=STATUS_COMMITTED) media.delete(saved.storageKey());}});
            var content=Content.create("Studio post",Platform.INSTAGRAM,type==MediaType.VIDEO ? ContentType.REEL : ContentType.POST,approval.caption(),List.of(),null);
            content.addMedia(type,saved.storageKey(),null,null,null);
            if(mode.equals("MANUAL")) content.recordManualPublication(when);
            else content.schedule(mode.equals("NOW")?OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(1):when);
            contents.saveAndFlush(content);
            UUID id=UUID.randomUUID();
            jdbc.update("INSERT INTO studio_publication(id,draft_id,revision_id,review_id,content_id,mode,permalink,published_at,recorded_by,source) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    id,draftId,revision,approval.reviewId(),content.id(),mode,permalink,when!=null && mode.equals("MANUAL")?when:null,"operator",mode.equals("MANUAL")?"OPERATOR_CONFIRMED":"STUDIO");
            return read(id);
        });
    }
    @Transactional(readOnly=true)
    public JsonNode read(UUID publicationId) {
        var rows=jdbc.query("SELECT p.id,p.content_id,p.revision_id,p.mode,p.permalink,COALESCE(p.published_at,c.published_at),c.status FROM studio_publication p JOIN content c ON c.id=p.content_id WHERE p.id=?",
                (rs,n)->{var out=json.createObjectNode().put("id",rs.getObject(1,UUID.class).toString()).put("contentId",rs.getObject(2,UUID.class).toString()).put("revisionId",rs.getObject(3,UUID.class).toString()).put("mode",rs.getString(4)).put("state",rs.getString(7));
                    if(rs.getString(5)!=null)out.put("permalink",rs.getString(5));if(rs.getObject(6,OffsetDateTime.class)!=null)out.put("publishedAt",rs.getObject(6,OffsetDateTime.class).toString());return (JsonNode)out;},publicationId);
        if(rows.isEmpty()) throw new NoSuchElementException("Publication not found");return rows.getFirst();
    }
    @Transactional(readOnly=true)
    public JsonNode list(UUID draftId) {
        if(jdbc.queryForObject("SELECT count(*) FROM studio_draft WHERE id=?",Integer.class,draftId)==0) throw new NoSuchElementException("Draft not found");
        var result=json.createArrayNode();for(UUID id:jdbc.query("SELECT id FROM studio_publication WHERE draft_id=? ORDER BY created_at DESC",(rs,n)->rs.getObject(1,UUID.class),draftId))result.add(read(id));return result;
    }
    @Transactional(readOnly=true)
    public JsonNode metrics(UUID publicationId) {
        var publication=read(publicationId);String state=publication.path("state").asText();
        var result=json.createObjectNode().put("publicationId",publicationId.toString());var observations=result.putArray("observations");
        jdbc.query("SELECT DISTINCT ON (metric) metric,value,observed_at,source FROM studio_publication_metric WHERE publication_id=? ORDER BY metric,observed_at DESC,source",rs->{
            var observed=rs.getObject(3,OffsetDateTime.class);boolean stale=observed.toInstant().isBefore(java.time.Instant.now().minusSeconds(24*3600));
            observations.addObject().put("metric",rs.getString(1)).put("value",rs.getLong(2)).put("observedAt",observed.toString()).put("source",rs.getString(4)).put("freshness",stale?"STALE":"FRESH");
        },publicationId);
        boolean stale=false;for(var item:observations)if(item.path("freshness").asText().equals("STALE"))stale=true;
        result.put("status",observations.isEmpty()?((state.equals("SCHEDULED") || state.equals("PUBLISHING"))?"PENDING":"UNAVAILABLE"):stale?"STALE":"AVAILABLE");return result;
    }
    private static OffsetDateTime parseTime(String value) {try{return OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC);}catch(Exception e){throw new IllegalArgumentException("Invalid publication time",e);}}
    private static String normalizePermalink(String value) {
        try {
            var uri=URI.create(value);String host=uri.getHost();String path=uri.getPath();
            if(!"https".equalsIgnoreCase(uri.getScheme()) || host==null || !(host.equalsIgnoreCase("instagram.com") || host.equalsIgnoreCase("www.instagram.com")) || uri.getUserInfo()!=null || uri.getPort()!=-1 || path==null || !path.matches("/(p|reel)/[A-Za-z0-9_-]+/?")) throw new IllegalArgumentException("Invalid Instagram post link");
            return "https://www.instagram.com"+path.replaceAll("/$","")+"/";
        } catch(IllegalArgumentException e){throw new IllegalArgumentException("Invalid Instagram post link",e);}
    }
    public static final class PublicationException extends RuntimeException {public PublicationException(String code){super(code);}}
}
