package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import javax.imageio.ImageIO;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes=StudioReviewHttpTest.Config.class,properties={"spring.config.location=optional:classpath:/test-isolated.properties","spring.jpa.hibernate.ddl-auto=validate","studio.enabled=true","studio.review.enabled=true","studio.password=test-password","studio.origin=http://localhost","studio.review-ui-url=http://localhost/review","studio.target-account=pilot-account","studio.publication.enabled=true","studio.publication.public-origin=https://example.test"})
@AutoConfigureMockMvc @Testcontainers
class StudioManualNoCredentialHttpTest {
 @Container static final PostgreSQLContainer<?> db=new PostgreSQLContainer<>("postgres:16-alpine");
 @DynamicPropertySource static void database(DynamicPropertyRegistry p){p.add("spring.datasource.url",db::getJdbcUrl);p.add("spring.datasource.username",db::getUsername);p.add("spring.datasource.password",db::getPassword);}
 @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc;
 @Autowired StudioIdempotency keys; @Autowired DraftRevisionStore drafts; @Autowired StudioAssetStore assets; @Autowired com.globalcodelabs.socialmediaplanner.infrastructure.encryption.AesGcmCredentialCipher cipher;
 @MockitoBean DefaultSourceTextExtractor extractor;
 @Test void approvedRevisionCanBeRecordedManuallyWithoutInstagramCredential() throws Exception {
  assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM api_credential WHERE credential_type='SOCIAL_PLATFORM' AND provider_name='instagram' AND is_active",Integer.class));
  var login=mvc.perform(post("/api/studio/v1/session").header("Origin","http://localhost").contentType("application/json").content("{\"password\":\"test-password\"}")).andExpect(status().isOk()).andReturn();
  var session=(MockHttpSession)login.getRequest().getSession(false);
  var png=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(4,4,BufferedImage.TYPE_INT_RGB),"png",png);
  var upload=mvc.perform(multipart("/api/studio/v1/assets").file(new MockMultipartFile("file","poster.png","image/png",png.toByteArray())).session(session).header("Origin","http://localhost").header("Idempotency-Key","nocred-poster-001")).andExpect(status().isCreated()).andReturn();
  String asset=json.readTree(upload.getResponse().getContentAsString()).path("id").asText();
  var create=json.createObjectNode().put("brief","concert");create.putArray("sources").addObject().put("kind","CANVA").put("designUrl","https://www.canva.com/design/example/edit").put("assetId",asset);
  var created=mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","nocred-draft-001").contentType("application/json").content(create.toString())).andExpect(status().isCreated()).andReturn();
  var draft=json.readTree(created.getResponse().getContentAsString());String id=draft.path("id").asText();
  var edit=json.createObjectNode().put("revisionId",draft.path("revisionId").asText()).put("caption","Approved text");
  var edited=mvc.perform(patch("/api/studio/v1/drafts/"+id).session(session).header("Origin","http://localhost").header("Idempotency-Key","nocred-edit-001").contentType("application/json").content(edit.toString())).andExpect(status().isOk()).andReturn();
  String revision=json.readTree(edited.getResponse().getContentAsString()).path("revisionId").asText();
  var review=mvc.perform(post("/api/studio/v1/drafts/"+id+"/reviews").session(session).header("Origin","http://localhost").header("Idempotency-Key","nocred-review-001").contentType("application/json").content(json.createObjectNode().put("revisionId",revision).toString())).andExpect(status().isCreated()).andReturn();
  String token=URI.create(json.readTree(review.getResponse().getContentAsString()).path("reviewUrl").asText()).getFragment();
  mvc.perform(get("/api/studio/v1/review").header("Authorization","Bearer "+token)).andExpect(status().isOk()).andExpect(jsonPath("$.caption").value("Approved text"));
  mvc.perform(post("/api/studio/v1/review/decision").header("Authorization","Bearer "+token).header("Idempotency-Key","nocred-decision-001").contentType("application/json").content(json.createObjectNode().put("revisionId",revision).put("decision","APPROVED").toString())).andExpect(status().isOk());
  var differentTarget=new StudioReviewStore(jdbc,json,keys,drafts,assets,cipher,"http://localhost","http://localhost/review","another-account");
  var stale=assertThrows(StudioReviewStore.ReviewException.class,()->differentTarget.view(token));assertEquals("STALE_REVISION",stale.getMessage());
  assertEquals("pilot-account",jdbc.queryForObject("SELECT account_identifier FROM studio_review WHERE draft_id=? AND revision_id=?",String.class,UUID.fromString(id),UUID.fromString(revision)));
  mvc.perform(get("/api/studio/v1/drafts/"+id).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.reviewState").value("APPROVED"));
  var automatic=json.createObjectNode().put("revisionId",revision).put("mode","NOW");
  mvc.perform(post("/api/studio/v1/drafts/"+id+"/publications").session(session).header("Origin","http://localhost").header("Idempotency-Key","nocred-auto-001").contentType("application/json").content(automatic.toString())).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("PUBLISH_CREDENTIAL_REQUIRED"));
  var manual=json.createObjectNode().put("revisionId",revision).put("mode","MANUAL").put("permalink","https://www.instagram.com/p/fixture/").put("publishedAt",OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1).toString());
  var published=mvc.perform(post("/api/studio/v1/drafts/"+id+"/publications").session(session).header("Origin","http://localhost").header("Idempotency-Key","nocred-manual-001").contentType("application/json").content(manual.toString())).andExpect(status().isCreated()).andExpect(jsonPath("$.state").value("PUBLISHED")).andReturn();
  var pub=json.readTree(published.getResponse().getContentAsString());
  mvc.perform(get("/api/studio/v1/publications/"+pub.path("id").asText()+"/metrics").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UNAVAILABLE")).andExpect(jsonPath("$.observations").isEmpty());
 }
}
