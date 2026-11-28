package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.domain.model.ApplicationSetting;
import com.globalcodelabs.socialmediaplanner.domain.repository.ApplicationSettingRepository;
import com.globalcodelabs.socialmediaplanner.infrastructure.encryption.AesGcmCredentialCipher;
import com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.util.Base64;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes=StudioReviewHttpTest.Config.class,properties={"spring.config.location=optional:classpath:/test-isolated.properties","spring.jpa.hibernate.ddl-auto=validate","studio.enabled=true","studio.review.enabled=true","studio.password=test-password","studio.origin=http://localhost","studio.review-ui-url=http://localhost/review","studio.publication.enabled=true","studio.publication.public-origin=https://example.test"})
@AutoConfigureMockMvc @Testcontainers
class StudioReviewHttpTest {
 @Container static final PostgreSQLContainer<?> db=new PostgreSQLContainer<>("postgres:16-alpine");
 @DynamicPropertySource static void database(DynamicPropertyRegistry p){p.add("spring.datasource.url",db::getJdbcUrl);p.add("spring.datasource.username",db::getUsername);p.add("spring.datasource.password",db::getPassword);}
 @Configuration(proxyBeanMethods=false) @EnableAutoConfiguration @EntityScan(basePackageClasses=ApplicationSetting.class) @EnableJpaRepositories(basePackageClasses=ApplicationSettingRepository.class)
 @Import({DraftRevisionStore.class,StudioSceneStore.class,StudioAssetStore.class,StudioAssetValidator.class,StudioIdempotency.class,StudioService.class,StudioController.class,StudioReviewStore.class,StudioReviewController.class,StudioPublicationStore.class,StudioPublicationController.class,StudioPublicationGuard.class,StudioPublicMediaController.class,com.globalcodelabs.socialmediaplanner.application.service.ContentService.class,com.globalcodelabs.socialmediaplanner.infrastructure.storage.LocalMediaStorage.class})
 static class Config {
  @Bean AesGcmCredentialCipher cipher(){return new AesGcmCredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));}
  @Bean com.globalcodelabs.socialmediaplanner.infrastructure.storage.StorageProperties storage() throws Exception {var p=new com.globalcodelabs.socialmediaplanner.infrastructure.storage.StorageProperties();p.setUploadDir(java.nio.file.Files.createTempDirectory("studio-review-test").toString());return p;}
 }
 @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc; @Autowired StudioPublicationGuard publicationGuard; @Autowired DraftRevisionStore revisionStore; @Autowired com.globalcodelabs.socialmediaplanner.application.service.ContentService contentService; @Autowired com.globalcodelabs.socialmediaplanner.domain.repository.ContentRepository contentRepository; @MockitoBean DefaultSourceTextExtractor extractor;

 @Test void customerReviewsOnlyPinnedPosterAndCaptionAndOldLinkExpiresOnEdit() throws Exception {
  jdbc.update("INSERT INTO api_credential(id,credential_type,provider_name,account_identifier,encrypted_access_token,is_active) VALUES (?,'SOCIAL_PLATFORM','instagram','account-1','test-encrypted',true) ON CONFLICT DO NOTHING",UUID.randomUUID());
  jdbc.update("UPDATE api_credential SET account_identifier='account-1',is_active=true WHERE provider_name='instagram'");
  var login=mvc.perform(post("/api/studio/v1/session").header("Origin","http://localhost").contentType("application/json").content("{\"password\":\"test-password\"}")).andExpect(status().isOk()).andReturn();
  var session=(MockHttpSession)login.getRequest().getSession(false);
  var png=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_RGB),"png",png);
  var uploaded=mvc.perform(multipart("/api/studio/v1/assets").file(new MockMultipartFile("file","poster.png","image/png",png.toByteArray())).session(session).header("Origin","http://localhost").header("Idempotency-Key","review-poster-001")).andExpect(status().isCreated()).andReturn();
  String assetId=json.readTree(uploaded.getResponse().getContentAsString()).path("id").asText();
  var create=json.createObjectNode().put("brief","Concert");create.putArray("sources").addObject().put("kind","CANVA").put("designUrl","https://www.canva.com/design/example/edit").put("assetId",assetId);
  var created=mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","review-draft-001").contentType("application/json").content(create.toString())).andExpect(status().isCreated()).andReturn();
  var draft=json.readTree(created.getResponse().getContentAsString());String id=draft.path("id").asText();
  var edit=json.createObjectNode().put("revisionId",draft.path("revisionId").asText()).put("caption","Final caption");
  var edited=mvc.perform(patch("/api/studio/v1/drafts/"+id).session(session).header("Origin","http://localhost").header("Idempotency-Key","review-edit-001").contentType("application/json").content(edit.toString())).andExpect(status().isOk()).andReturn();
  String revision=json.readTree(edited.getResponse().getContentAsString()).path("revisionId").asText();
  var input=json.createObjectNode().put("revisionId",revision);
  var requested=mvc.perform(post("/api/studio/v1/drafts/"+id+"/reviews").session(session).header("Origin","http://localhost").header("Idempotency-Key","review-link-001").contentType("application/json").content(input.toString())).andExpect(status().isCreated()).andReturn();
  String url=json.readTree(requested.getResponse().getContentAsString()).path("reviewUrl").asText();String token=URI.create(url).getFragment();assertNotNull(token);
  var view=mvc.perform(get("/api/studio/v1/review").header("Authorization","Bearer "+token)).andExpect(status().isOk()).andExpect(jsonPath("$.caption").value("Final caption")).andExpect(jsonPath("$.mediaType").value("IMAGE")).andReturn();
  var viewJson=json.readTree(view.getResponse().getContentAsString());mvc.perform(get(URI.create(viewJson.path("assetUrl").asText()))).andExpect(status().isOk()).andExpect(content().bytes(png.toByteArray()));
  var decision=json.createObjectNode().put("revisionId",revision).put("decision","APPROVED");
  mvc.perform(post("/api/studio/v1/review/decision").header("Authorization","Bearer "+token).header("Idempotency-Key","review-decision-001").contentType("application/json").content(decision.toString())).andExpect(status().isOk()).andExpect(jsonPath("$.decision").value("APPROVED"));
  mvc.perform(get("/api/studio/v1/drafts/"+id).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.reviewState").value("APPROVED"));
  assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM studio_review WHERE token_hash=?",Integer.class,token));
  assertFalse(jdbc.queryForObject("SELECT response_body::text FROM studio_idempotency WHERE operation=?",String.class,"requestReview:"+id).contains(token));
  var next=json.createObjectNode().put("revisionId",revision).put("caption","Changed caption");
  var nextEdited=mvc.perform(patch("/api/studio/v1/drafts/"+id).session(session).header("Origin","http://localhost").header("Idempotency-Key","review-edit-002").contentType("application/json").content(next.toString())).andExpect(status().isOk()).andReturn();
  mvc.perform(get("/api/studio/v1/review").header("Authorization","Bearer "+token)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STALE_REVISION"));
  mvc.perform(get(URI.create(viewJson.path("assetUrl").asText()))).andExpect(status().isConflict());
  String nextRevision=json.readTree(nextEdited.getResponse().getContentAsString()).path("revisionId").asText();
  var nextInput=json.createObjectNode().put("revisionId",nextRevision);
  var nextLink=mvc.perform(post("/api/studio/v1/drafts/"+id+"/reviews").session(session).header("Origin","http://localhost").header("Idempotency-Key","review-link-002").contentType("application/json").content(nextInput.toString())).andExpect(status().isCreated()).andReturn();
  String nextToken=URI.create(json.readTree(nextLink.getResponse().getContentAsString()).path("reviewUrl").asText()).getFragment();
  jdbc.update("UPDATE api_credential SET account_identifier='account-2' WHERE provider_name='instagram'");
  mvc.perform(get("/api/studio/v1/review").header("Authorization","Bearer "+nextToken)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STALE_REVISION"));
  jdbc.update("UPDATE api_credential SET account_identifier='account-1' WHERE provider_name='instagram'");
  jdbc.update("UPDATE studio_review SET expires_at=now()-interval '1 second' WHERE draft_id=? AND revoked_at IS NULL",UUID.fromString(id));
  mvc.perform(get("/api/studio/v1/review").header("Authorization","Bearer "+nextToken)).andExpect(status().isGone()).andExpect(jsonPath("$.code").value("REVIEW_EXPIRED"));
  var finalLink=mvc.perform(post("/api/studio/v1/drafts/"+id+"/reviews").session(session).header("Origin","http://localhost").header("Idempotency-Key","review-link-003").contentType("application/json").content(nextInput.toString())).andExpect(status().isCreated()).andReturn();
  String finalToken=URI.create(json.readTree(finalLink.getResponse().getContentAsString()).path("reviewUrl").asText()).getFragment();
  var finalDecision=json.createObjectNode().put("revisionId",nextRevision).put("decision","APPROVED");
  mvc.perform(post("/api/studio/v1/review/decision").header("Authorization","Bearer "+finalToken).header("Idempotency-Key","review-decision-002").contentType("application/json").content(finalDecision.toString())).andExpect(status().isOk());
  var manual=json.createObjectNode().put("revisionId",nextRevision).put("mode","MANUAL").put("permalink","https://www.instagram.com/p/Example/").put("publishedAt",java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1).toString());
  var published=mvc.perform(post("/api/studio/v1/drafts/"+id+"/publications").session(session).header("Origin","http://localhost").header("Idempotency-Key","manual-publish-001").contentType("application/json").content(manual.toString())).andExpect(status().isCreated()).andExpect(jsonPath("$.state").value("PUBLISHED")).andReturn();
  var publication=json.readTree(published.getResponse().getContentAsString());String contentId=publication.path("contentId").asText();
  mvc.perform(post("/api/studio/v1/drafts/"+id+"/publications").session(session).header("Origin","http://localhost").header("Idempotency-Key","manual-publish-001").contentType("application/json").content(manual.toString())).andExpect(status().isCreated()).andExpect(jsonPath("$.id").value(publication.path("id").asText()));
  mvc.perform(post("/api/studio/v1/drafts/"+id+"/publications").session(session).header("Origin","http://localhost").header("Idempotency-Key","manual-publish-002").contentType("application/json").content(manual.toString())).andExpect(status().isConflict());
  mvc.perform(get("/api/studio/v1/publications/"+publication.path("id").asText()+"/metrics").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UNAVAILABLE")).andExpect(jsonPath("$.observations").isEmpty());
  jdbc.update("INSERT INTO studio_publication_metric(publication_id,metric,value,observed_at,source) VALUES (?,'LIKES',17,now(),'instagram_graph')",UUID.fromString(publication.path("id").asText()));
  mvc.perform(get("/api/studio/v1/publications/"+publication.path("id").asText()+"/metrics").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("AVAILABLE")).andExpect(jsonPath("$.observations[0].metric").value("LIKES")).andExpect(jsonPath("$.observations[0].value").value(17));
  assertThrows(com.globalcodelabs.socialmediaplanner.common.exception.DomainException.class,()->publicationGuard.requireLegacyMutable(UUID.fromString(contentId)));
  assertThrows(com.globalcodelabs.socialmediaplanner.common.exception.DomainException.class,()->contentService.schedule(UUID.fromString(contentId),java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).plusHours(1)));
  assertThrows(DraftRevisionStore.PublicationFrozenException.class,()->revisionStore.completeCaption(UUID.fromString(id),UUID.fromString(revision),"Delayed generated caption"));
  assertEquals("PUBLISHED",jdbc.queryForObject("SELECT status FROM content WHERE id=?",String.class,UUID.fromString(contentId)));
  var frozen=json.createObjectNode().put("revisionId",nextRevision).put("caption","Must not change");
  mvc.perform(patch("/api/studio/v1/drafts/"+id).session(session).header("Origin","http://localhost").header("Idempotency-Key","frozen-edit-001").contentType("application/json").content(frozen.toString())).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PUBLICATION_FROZEN"));
 }
 @Test void approvedPosterCanBeScheduledAndOnlySignedMediaCanBeRead() throws Exception {
  jdbc.update("INSERT INTO api_credential(id,credential_type,provider_name,account_identifier,encrypted_access_token,is_active) VALUES (?,'SOCIAL_PLATFORM','instagram','account-1','test-encrypted',true) ON CONFLICT DO NOTHING",UUID.randomUUID());
  jdbc.update("UPDATE api_credential SET account_identifier='account-1',is_active=true WHERE provider_name='instagram'");
  var login=mvc.perform(post("/api/studio/v1/session").header("Origin","http://localhost").contentType("application/json").content("{\"password\":\"test-password\"}")).andExpect(status().isOk()).andReturn();
  var session=(MockHttpSession)login.getRequest().getSession(false);
  var png=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_RGB),"png",png);
  var uploaded=mvc.perform(multipart("/api/studio/v1/assets").file(new MockMultipartFile("file","poster.png","image/png",png.toByteArray())).session(session).header("Origin","http://localhost").header("Idempotency-Key","schedule-poster-001")).andExpect(status().isCreated()).andReturn();
  String assetId=json.readTree(uploaded.getResponse().getContentAsString()).path("id").asText();
  var create=json.createObjectNode().put("brief","Concert");create.putArray("sources").addObject().put("kind","CANVA").put("designUrl","https://www.canva.com/design/example/edit").put("assetId",assetId);
  var created=mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","schedule-draft-001").contentType("application/json").content(create.toString())).andExpect(status().isCreated()).andReturn();
  var draft=json.readTree(created.getResponse().getContentAsString());String id=draft.path("id").asText();
  var edit=json.createObjectNode().put("revisionId",draft.path("revisionId").asText()).put("caption","Approved caption");
  var edited=mvc.perform(patch("/api/studio/v1/drafts/"+id).session(session).header("Origin","http://localhost").header("Idempotency-Key","schedule-edit-001").contentType("application/json").content(edit.toString())).andExpect(status().isOk()).andReturn();
  String revision=json.readTree(edited.getResponse().getContentAsString()).path("revisionId").asText();
  var reviewInput=json.createObjectNode().put("revisionId",revision);
  var review=mvc.perform(post("/api/studio/v1/drafts/"+id+"/reviews").session(session).header("Origin","http://localhost").header("Idempotency-Key","schedule-review-001").contentType("application/json").content(reviewInput.toString())).andExpect(status().isCreated()).andReturn();
  String token=URI.create(json.readTree(review.getResponse().getContentAsString()).path("reviewUrl").asText()).getFragment();
  var approve=json.createObjectNode().put("revisionId",revision).put("decision","APPROVED");
  mvc.perform(post("/api/studio/v1/review/decision").header("Authorization","Bearer "+token).header("Idempotency-Key","schedule-decision-001").contentType("application/json").content(approve.toString())).andExpect(status().isOk());
  var scheduled=json.createObjectNode().put("revisionId",revision).put("mode","SCHEDULE").put("scheduledAt",java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).plusHours(2).toString());
  var response=mvc.perform(post("/api/studio/v1/drafts/"+id+"/publications").session(session).header("Origin","http://localhost").header("Idempotency-Key","schedule-submit-001").contentType("application/json").content(scheduled.toString())).andExpect(status().isCreated()).andExpect(jsonPath("$.state").value("SCHEDULED")).andReturn();
  UUID contentId=UUID.fromString(json.readTree(response.getResponse().getContentAsString()).path("contentId").asText());
  assertThrows(com.globalcodelabs.socialmediaplanner.common.exception.DomainException.class,()->publicationGuard.requireLegacyMutable(contentId));
  jdbc.update("UPDATE content SET status='PUBLISHING',publish_operation_id=?,publishing_started_at=now() WHERE id=?",UUID.randomUUID(),contentId);
  var content=contentRepository.findWithMediaById(contentId).orElseThrow();var stored=content.findMedia(com.globalcodelabs.socialmediaplanner.domain.enums.MediaType.IMAGE).orElseThrow();
  var credential=new com.globalcodelabs.socialmediaplanner.infrastructure.publishing.PlatformCredential("instagram","account-1","test-token");
  var request=new com.globalcodelabs.socialmediaplanner.infrastructure.publishing.PublishContentRequest(contentId,com.globalcodelabs.socialmediaplanner.domain.enums.Platform.INSTAGRAM,com.globalcodelabs.socialmediaplanner.domain.enums.ContentType.POST,content.text(),java.util.List.of(),java.util.List.of(new com.globalcodelabs.socialmediaplanner.infrastructure.publishing.PublishMedia(com.globalcodelabs.socialmediaplanner.domain.enums.MediaType.IMAGE,stored.storageKey(),null,null)),credential);
  var prepared=publicationGuard.prepare(request);URI mediaUrl=URI.create(prepared.media().getFirst().publicUrl());
  mvc.perform(get(mediaUrl)).andExpect(status().isOk()).andExpect(content().bytes(png.toByteArray()));
  mvc.perform(get(mediaUrl.getPath()).param("expires","1").param("signature","invalid")).andExpect(status().isForbidden());
  jdbc.update("UPDATE api_credential SET account_identifier='account-2' WHERE provider_name='instagram'");
  assertThrows(StudioReviewStore.ReviewException.class,()->publicationGuard.prepare(request));
 }

}
