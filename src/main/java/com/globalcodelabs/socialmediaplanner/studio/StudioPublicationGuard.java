package com.globalcodelabs.socialmediaplanner.studio;

import com.globalcodelabs.socialmediaplanner.common.exception.DomainException;
import com.globalcodelabs.socialmediaplanner.domain.enums.MediaType;
import com.globalcodelabs.socialmediaplanner.domain.repository.ContentRepository;
import com.globalcodelabs.socialmediaplanner.infrastructure.storage.LocalMediaStorage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

/** Guards Studio-origin content while leaving independent legacy records unchanged. */
@Component
public class StudioPublicationGuard {
    private final JdbcTemplate jdbc; private final StudioReviewStore reviews;
    private final ContentRepository contents; private final LocalMediaStorage media; private final String publicOrigin;
    private final byte[] mediaKey=new byte[32];
    public StudioPublicationGuard(JdbcTemplate jdbc,StudioReviewStore reviews,ContentRepository contents,LocalMediaStorage media,
                                  @org.springframework.beans.factory.annotation.Value("${studio.publication.public-origin:}") String publicOrigin) {
        this.jdbc=jdbc;this.reviews=reviews;this.contents=contents;this.media=media;this.publicOrigin=publicOrigin;
        new java.security.SecureRandom().nextBytes(mediaKey);
    }
    @Transactional(readOnly=true)
    public void requireLegacyMutable(UUID contentId) {
        if(jdbc.queryForObject("SELECT count(*) FROM studio_publication WHERE content_id=?",Integer.class,contentId)>0)
            throw new DomainException("Studio content is frozen; use the Studio workflow");
    }
    @Transactional
    public boolean verifyDispatch(UUID contentId,String account) {
        var rows=jdbc.query("SELECT draft_id,revision_id,mode FROM studio_publication WHERE content_id=?",
                (rs,n)->new Binding(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3)),contentId);
        if(rows.isEmpty()) return false;
        var binding=rows.getFirst();
        if(binding.mode().equals("MANUAL")) throw new DomainException("Manual publication cannot be submitted automatically");
        var approval=reviews.approved(binding.draft(),binding.revision());
        if(!approval.account().equals(account)) throw new DomainException("Approved account changed");
        var content=contents.findWithMediaById(contentId).orElseThrow(()->new DomainException("Studio content not found"));
        if(!content.text().equals(approval.caption()) || !content.hashtags().isEmpty()) throw new DomainException("Approved caption changed");
        var image=content.media().size()==1 ? content.media().getFirst() : null;
        if(approval.assetId()==null || image==null || !hash(media.read(image.storageKey()).bytes()).equals(approval.assetHash()))
            throw new DomainException("Approved media changed");
        return true;
    }
    @Transactional
    public com.globalcodelabs.socialmediaplanner.infrastructure.publishing.PublishContentRequest prepare(com.globalcodelabs.socialmediaplanner.infrastructure.publishing.PublishContentRequest request) {
        if(!verifyDispatch(request.contentId(),request.credential().accountIdentifier())) return request;
        var content=contents.findWithMediaById(request.contentId()).orElseThrow(()->new DomainException("Studio content not found"));
        var currentImage=content.media().getFirst();
        if(!request.text().equals(content.text()) || !request.hashtags().equals(content.hashtags()) || request.media().size()!=1 ||
                request.media().getFirst().mediaType()!=currentImage.mediaType() || !request.media().getFirst().storageKey().equals(currentImage.storageKey()))
            throw new DomainException("Publication snapshot changed");
        requirePublicOrigin();
        long expires=java.time.Instant.now().plusSeconds(900).getEpochSecond();
        String base=publicOrigin.endsWith("/")?publicOrigin.substring(0,publicOrigin.length()-1):publicOrigin;
        String url=base+"/api/studio/v1/publication-media/"+request.contentId()+"?expires="+expires+"&signature="+sign(request.contentId(),expires);
        var replacement=request.media().stream().map(m->new com.globalcodelabs.socialmediaplanner.infrastructure.publishing.PublishMedia(m.mediaType(),m.storageKey(),url,m.modelProvider())).toList();
        return new com.globalcodelabs.socialmediaplanner.infrastructure.publishing.PublishContentRequest(request.contentId(),request.platform(),request.contentType(),request.text(),request.hashtags(),replacement,request.credential());
    }
    public void requirePublicOrigin() {
        java.net.URI origin;
        try {origin=java.net.URI.create(publicOrigin);} catch(Exception e) {throw new DomainException("Public HTTPS media origin is not configured");}
        if(!"https".equalsIgnoreCase(origin.getScheme()) || origin.getHost()==null || origin.getUserInfo()!=null || origin.getQuery()!=null || origin.getFragment()!=null || !(origin.getPath().isEmpty() || origin.getPath().equals("/")))
            throw new DomainException("Public HTTPS media origin is not configured");
    }
    @Transactional
    public com.globalcodelabs.socialmediaplanner.infrastructure.storage.StoredMediaContent publicMedia(UUID contentId,long expires,String signature) {
        if(expires<java.time.Instant.now().getEpochSecond() || !MessageDigest.isEqual(sign(contentId,expires).getBytes(java.nio.charset.StandardCharsets.US_ASCII),signature.getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
            throw new DomainException("Invalid media signature");
        var accounts=jdbc.query("SELECT r.account_identifier FROM studio_publication p JOIN studio_review r ON r.id=p.review_id JOIN content c ON c.id=p.content_id WHERE p.content_id=? AND c.status='PUBLISHING'",(rs,n)->rs.getString(1),contentId);
        if(accounts.size()!=1 || !verifyDispatch(contentId,accounts.getFirst())) throw new DomainException("Media unavailable");
        var content=contents.findWithMediaById(contentId).orElseThrow(()->new DomainException("Content unavailable"));
        return media.read(content.media().getFirst().storageKey());
    }
    private String sign(UUID id,long expires) {
        try {var mac=javax.crypto.Mac.getInstance("HmacSHA256");mac.init(new javax.crypto.spec.SecretKeySpec(mediaKey,"HmacSHA256"));return HexFormat.of().formatHex(mac.doFinal((id+":"+expires).getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    private String hash(byte[] bytes) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(Exception e) {throw new IllegalStateException(e);}
    }
    private record Binding(UUID draft,UUID revision,String mode) { }
}
