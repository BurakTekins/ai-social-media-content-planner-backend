package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.infrastructure.encryption.AesGcmCredentialCipher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.NoSuchElementException;
import java.util.UUID;

/** Revision-scoped customer review. Stored bearer tokens are hashed; replay data is encrypted. */
@Service
public class StudioReviewStore {
    private final JdbcTemplate jdbc; private final ObjectMapper json; private final StudioIdempotency idempotency;
    private final DraftRevisionStore drafts; private final StudioAssetStore assets; private final AesGcmCredentialCipher cipher;
    private final String origin; private final String reviewUi; private final String targetAccount; private final byte[] mediaKey=new byte[32];
    public StudioReviewStore(JdbcTemplate jdbc,ObjectMapper json,StudioIdempotency idempotency,DraftRevisionStore drafts,
                             StudioAssetStore assets,AesGcmCredentialCipher cipher,@Value("${studio.origin:}") String origin,
                             @Value("${studio.review-ui-url:}") String reviewUi,@Value("${studio.target-account:}") String targetAccount) {
        this.jdbc=jdbc;this.json=json;this.idempotency=idempotency;this.drafts=drafts;this.assets=assets;this.cipher=cipher;
        this.origin=origin;this.reviewUi=reviewUi;this.targetAccount=targetAccount.trim();new SecureRandom().nextBytes(mediaKey);
    }

    @Transactional
    public JsonNode request(UUID draftId,String key,JsonNode input) {
        if(!input.isObject() || input.size()!=1 || !input.path("revisionId").isTextual()) throw new IllegalArgumentException("revisionId required");
        UUID revisionId=UUID.fromString(input.path("revisionId").asText());
        if(!validBase(reviewUi) || !validBase(origin) || !sameOrigin(reviewUi,origin)) throw new IllegalStateException("Review URL is not configured");
        var saved=idempotency.executeJson("operator","requestReview:"+draftId,key,input,()->{
            UUID current=lockDraft(draftId);
            if(jdbc.queryForObject("SELECT count(*) FROM studio_publication WHERE draft_id=?",Integer.class,draftId)>0) throw new ReviewException("PUBLICATION_FROZEN");
            if(!current.equals(revisionId)) throw new DraftRevision.StaleRevisionException(current);
            var revision=drafts.readRevision(draftId,revisionId);
            if(revision.exportStatus().equals("STALE")) throw new ReviewException("STALE_EXPORT");
            UUID selected=revision.exportStatus().equals("READY") ? revision.exportAssetId() : revision.imageAssetId();
            if(revision.caption().isBlank() && selected==null) throw new ReviewException("EMPTY_OUTPUT");
            String account=activeAccount(true);
            UUID assetId=selected;
            String assetHash=assetId==null?null:hash(assets.read(assetId).content());
            jdbc.update("UPDATE studio_review SET revoked_at=now() WHERE draft_id=? AND revoked_at IS NULL",draftId);
            byte[] random=new byte[32];new SecureRandom().nextBytes(random);
            String token=Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            UUID reviewId=UUID.randomUUID(); Instant expiry=Instant.now().plusSeconds(72*3600);
            jdbc.update("INSERT INTO studio_review(id,draft_id,revision_id,token_hash,account_identifier,caption_hash,asset_id,asset_hash,expires_at) VALUES (?,?,?,?,?,?,?,?,?)",
                    reviewId,draftId,revisionId,hash(token.getBytes(StandardCharsets.UTF_8)),account,hash(revision.caption().getBytes(StandardCharsets.UTF_8)),assetId,assetHash,Timestamp.from(expiry));
            return json.createObjectNode().put("revisionId",revisionId.toString()).put("expiresAt",expiry.toString()).put("tokenCipher",cipher.encrypt(token));
        });
        return json.createObjectNode().put("revisionId",saved.path("revisionId").asText())
                .put("expiresAt",saved.path("expiresAt").asText()).put("reviewUrl",reviewUi+"#"+cipher.decrypt(saved.path("tokenCipher").asText()));
    }

    @Transactional(readOnly=true)
    public JsonNode view(String token) {return customerView(validateToken(token,false));}

    @Transactional
    public JsonNode decide(String token,String key,JsonNode input) {
        if(!input.isObject() || !input.path("revisionId").isTextual() || !input.path("decision").isTextual()) throw new IllegalArgumentException("Invalid decision");
        input.fieldNames().forEachRemaining(name->{if(!java.util.Set.of("revisionId","decision","note").contains(name)) throw new IllegalArgumentException("Invalid decision field");});
        String decision=input.path("decision").asText();
        if(!java.util.Set.of("APPROVED","CHANGES_REQUESTED").contains(decision) || (input.has("note") && !input.path("note").isTextual())) throw new IllegalArgumentException("Invalid decision");
        String principal="review:"+tokenHash(token);
        var validated=validateToken(token,true);
        return idempotency.executeJson(principal,"recordDecision",key,input,()->{
            var review=validated;
            if(!review.revision().toString().equals(input.path("revisionId").asText())) throw new DraftRevision.StaleRevisionException(review.revision());
            if(!review.decision().equals("PENDING")) throw new ReviewException("DECISION_RECORDED");
            jdbc.update("UPDATE studio_review SET decision=?,note=? WHERE id=?",decision,input.has("note")?input.path("note").asText():null,review.id());
            return customerView(new Review(review.id(),review.draft(),review.revision(),review.account(),review.captionHash(),review.asset(),review.assetHash(),decision,review.expires(),review.revoked()));
        });
    }

    @Transactional(readOnly=true)
    public StudioAssetStore.Asset media(UUID reviewId,long expires,String signature) {
        if(expires<Instant.now().getEpochSecond() || !MessageDigest.isEqual(sign(reviewId,expires).getBytes(StandardCharsets.US_ASCII),signature.getBytes(StandardCharsets.US_ASCII))) throw new ReviewException("INVALID_MEDIA_URL");
        var review=loadById(reviewId,false); validate(review,false,true);
        if(review.asset()==null) throw new NoSuchElementException("Media not found");
        return assets.read(review.asset());
    }

    private JsonNode customerView(Review review) {
        var revision=drafts.readRevision(review.draft(),review.revision());
        var out=json.createObjectNode().put("revisionId",review.revision().toString()).put("caption",revision.caption()).put("decision",review.decision());
        if(review.asset()==null) out.put("mediaType","TEXT");
        else {
            var asset=assets.read(review.asset()); long expiry=Instant.now().plusSeconds(300).getEpochSecond();
            out.put("mediaType",asset.mimeType().startsWith("video/")?"VIDEO":"IMAGE");
            out.put("assetUrl",origin+"/api/studio/v1/review/assets/"+review.id()+"?expires="+expiry+"&signature="+sign(review.id(),expiry));
        }
        return out;
    }

    private Review validateToken(String token,boolean lock) {
        String digest=tokenHash(token);
        var ids=jdbc.query("SELECT id,draft_id FROM studio_review WHERE token_hash=?",(rs,n)->new UUID[]{rs.getObject(1,UUID.class),rs.getObject(2,UUID.class)},digest);
        if(ids.isEmpty()) throw new ReviewException("INVALID_REVIEW_TOKEN");
        if(lock) lockDraft(ids.getFirst()[1]);
        var review=loadById(ids.getFirst()[0],lock); validate(review,lock,true); return review;
    }
    private Review loadById(UUID id,boolean lock) {
        var rows=jdbc.query("SELECT id,draft_id,revision_id,account_identifier,caption_hash,asset_id,asset_hash,decision,expires_at,revoked_at FROM studio_review WHERE id=?"+(lock?" FOR UPDATE":""),
                (rs,n)->new Review(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getObject(6,UUID.class),rs.getString(7),rs.getString(8),rs.getTimestamp(9).toInstant(),rs.getTimestamp(10)!=null),id);
        if(rows.isEmpty()) throw new ReviewException("INVALID_REVIEW_TOKEN"); return rows.getFirst();
    }
    private void validate(Review review,boolean lock,boolean checkExpiry) {
        if(checkExpiry && !review.expires().isAfter(Instant.now())) throw new ReviewException("REVIEW_EXPIRED");
        if(review.revoked()) throw new ReviewException("STALE_REVISION");
        var current=jdbc.queryForObject("SELECT current_revision_id FROM studio_draft WHERE id=?",UUID.class,review.draft());
        if(!review.revision().equals(current)) throw new ReviewException("STALE_REVISION");
        String account;
        try {account=activeAccount(lock);} catch(IllegalStateException e) {throw new ReviewException("STALE_REVISION");}
        if(!review.account().equals(account)) throw new ReviewException("STALE_REVISION");
        if(!review.captionHash().equals(hash(drafts.readRevision(review.draft(),review.revision()).caption().getBytes(StandardCharsets.UTF_8)))) throw new ReviewException("STALE_REVISION");
        if(review.asset()!=null && !review.assetHash().equals(hash(assets.read(review.asset()).content()))) throw new ReviewException("STALE_REVISION");
    }
    /** Validates the frozen approved content and account; link expiry does not erase a decision. */
    @Transactional
    public Approval approved(UUID draftId,UUID revisionId) {
        UUID current=lockDraft(draftId);
        if(!current.equals(revisionId)) throw new DraftRevision.StaleRevisionException(current);
        var ids=jdbc.query("SELECT id FROM studio_review WHERE draft_id=? AND revision_id=? AND revoked_at IS NULL",(rs,n)->rs.getObject(1,UUID.class),draftId,revisionId);
        if(ids.isEmpty()) throw new ReviewException("APPROVAL_REQUIRED");
        var review=loadById(ids.getFirst(),true);
        validate(review,true,false);
        if(!review.decision().equals("APPROVED")) throw new ReviewException("APPROVAL_REQUIRED");
        var revision=drafts.readRevision(draftId,revisionId);
        return new Approval(review.id(),review.account(),review.asset(),review.assetHash(),revision.caption());
    }
    public record Approval(UUID reviewId,String account,UUID assetId,String assetHash,String caption) { }

    private UUID lockDraft(UUID id) {
        var rows=jdbc.query("SELECT current_revision_id FROM studio_draft WHERE id=? FOR UPDATE",(rs,n)->rs.getObject(1,UUID.class),id);
        if(rows.isEmpty()) throw new NoSuchElementException("Draft not found");return rows.getFirst();
    }
    private String activeAccount(boolean lock) {
        if(!targetAccount.isBlank()) return targetAccount;
        var accounts=jdbc.query("SELECT account_identifier FROM api_credential WHERE credential_type='SOCIAL_PLATFORM' AND provider_name='instagram' AND is_active=true AND account_identifier IS NOT NULL"+(lock?" FOR SHARE":""),(rs,n)->rs.getString(1));
        if(accounts.size()!=1 || accounts.getFirst().isBlank()) throw new IllegalStateException("One Instagram account must be configured");return accounts.getFirst();
    }
    private static boolean validBase(String value) {
        try {
            var uri=URI.create(value);String host=uri.getHost();
            boolean local=host!=null && java.util.Set.of("localhost","127.0.0.1","::1","[::1]").contains(host.toLowerCase(java.util.Locale.ROOT));
            return host!=null && ("https".equalsIgnoreCase(uri.getScheme()) || (local && "http".equalsIgnoreCase(uri.getScheme()))) && uri.getFragment()==null && uri.getUserInfo()==null;
        } catch(Exception e){return false;}
    }
    private static boolean sameOrigin(String left,String right) {
        var a=URI.create(left);var b=URI.create(right);
        int portA=a.getPort()==-1?(a.getScheme().equalsIgnoreCase("https")?443:80):a.getPort();
        int portB=b.getPort()==-1?(b.getScheme().equalsIgnoreCase("https")?443:80):b.getPort();
        return a.getScheme().equalsIgnoreCase(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost()) && portA==portB;
    }
    private String sign(UUID id,long expiry) {
        try {var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(mediaKey,"HmacSHA256"));return HexFormat.of().formatHex(mac.doFinal((id+":"+expiry).getBytes(StandardCharsets.UTF_8)));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    private static String tokenHash(String token) {
        if(token==null || !token.matches("[A-Za-z0-9_-]{43}")) throw new ReviewException("INVALID_REVIEW_TOKEN");
        return hash(token.getBytes(StandardCharsets.UTF_8));
    }
    private static String hash(byte[] bytes) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    private record Review(UUID id,UUID draft,UUID revision,String account,String captionHash,UUID asset,String assetHash,String decision,Instant expires,boolean revoked) { }
    public static final class ReviewException extends RuntimeException { public ReviewException(String code){super(code);} }
}
