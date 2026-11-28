package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.domain.model.ApplicationSetting;
import com.globalcodelabs.socialmediaplanner.domain.repository.ApplicationSettingRepository;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderClient;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes=StudioHttpTest.Config.class, properties={"spring.config.location=optional:classpath:/test-isolated.properties", "spring.jpa.hibernate.ddl-auto=validate", "studio.enabled=true", "studio.password=test-password", "studio.origin=http://localhost"})
@AutoConfigureMockMvc
@Testcontainers
class StudioHttpTest {
 @Container static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:16-alpine");
 @DynamicPropertySource static void db(DynamicPropertyRegistry p) { p.add("spring.datasource.url",db::getJdbcUrl); p.add("spring.datasource.username",db::getUsername); p.add("spring.datasource.password",db::getPassword); }
 @Configuration(proxyBeanMethods=false) @EnableAutoConfiguration @EntityScan(basePackageClasses=ApplicationSetting.class) @EnableJpaRepositories(basePackageClasses=ApplicationSettingRepository.class)
 @Import({DraftRevisionStore.class,StudioSceneStore.class,StudioAssetStore.class,StudioAssetValidator.class,StudioIdempotency.class,StudioService.class,StudioController.class}) static class Config {}
 @Autowired MockMvc mvc; @Autowired ObjectMapper json; @MockitoBean AiProviderClient provider; @MockitoBean com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor extractor;
 @Test void posterAndPdfRoundTrip() throws Exception {
  org.mockito.Mockito.when(extractor.extractDocumentBytes(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any())).thenReturn("Program");
  org.mockito.Mockito.when(extractor.extract(org.mockito.ArgumentMatchers.eq(com.globalcodelabs.socialmediaplanner.domain.enums.ContentSourceType.LINK),org.mockito.ArgumentMatchers.eq("https://example.org/info"))).thenReturn("Event information");
  var login=mvc.perform(post("/api/studio/v1/session").header("Origin","http://localhost").contentType("application/json").content("{\"password\":\"test-password\"}")).andExpect(status().isOk()).andReturn();
  var session=(org.springframework.mock.web.MockHttpSession) login.getRequest().getSession(false);
  var poster = new ByteArrayOutputStream(); ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_RGB),"png",poster);
  var result=mvc.perform(multipart("/api/studio/v1/assets").file(new MockMultipartFile("file","poster.png","image/png",poster.toByteArray())).session(session).header("Origin","http://localhost").header("Idempotency-Key","poster-001")).andExpect(status().isCreated()).andReturn();
  assertNotNull(json.readTree(result.getResponse().getContentAsString()).get("id"));
  var posterResponse=json.readTree(result.getResponse().getContentAsString());
  var posterUrl=java.net.URI.create(posterResponse.get("url").asText());
  mvc.perform(get(posterUrl).session(session)).andExpect(status().isOk()).andExpect(content().contentType("image/png"));
  mvc.perform(get(posterUrl)).andExpect(status().isUnauthorized());
  var pdf = new ByteArrayOutputStream();
  try(var doc=new PDDocument()) { var page=new PDPage(); doc.addPage(page); try(var stream=new PDPageContentStream(doc,page)) {stream.beginText(); stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),12); stream.newLineAtOffset(20,100); stream.showText("Program 21:00"); stream.endText();} doc.save(pdf); }
  var pdfResult=mvc.perform(multipart("/api/studio/v1/assets").file(new MockMultipartFile("file","program.pdf","application/pdf",pdf.toByteArray())).session(session).header("Origin","http://localhost").header("Idempotency-Key","program-001")).andExpect(status().isCreated()).andReturn();
  assertNotNull(json.readTree(pdfResult.getResponse().getContentAsString()).get("id"));
  String posterId=json.readTree(result.getResponse().getContentAsString()).get("id").asText();
  String pdfId=json.readTree(pdfResult.getResponse().getContentAsString()).get("id").asText();
  var create=json.createObjectNode().put("brief","Afişi koru"); var sources=create.putArray("sources");
  sources.addObject().put("kind","CANVA").put("designUrl","https://www.canva.com/design/example/edit").put("assetId",posterId);
  sources.addObject().put("kind","DOCUMENT").put("assetId",pdfId);
  var created=mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","draft-001").contentType("application/json").content(create.toString())).andExpect(status().isCreated()).andReturn();
  assertNotNull(json.readTree(created.getResponse().getContentAsString()).get("revisionId"));
  var draft=json.readTree(created.getResponse().getContentAsString()); String draftId=draft.get("id").asText(); String revision=draft.get("revisionId").asText();
  var edit=json.createObjectNode().put("revisionId",revision).put("caption","Cumartesi görüşelim!");
  var edited=mvc.perform(patch("/api/studio/v1/drafts/"+draftId).session(session).header("Origin","http://localhost").header("Idempotency-Key","edit-001").contentType("application/json").content(edit.toString())).andExpect(status().isOk()).andReturn();
  assertNotEquals(revision,json.readTree(edited.getResponse().getContentAsString()).get("revisionId").asText());
  var reopened=mvc.perform(get("/api/studio/v1/drafts/"+draftId).session(session)).andExpect(status().isOk()).andReturn();
  var saved=json.readTree(reopened.getResponse().getContentAsString());
  assertEquals("Cumartesi görüşelim!",saved.get("caption").asText());
  assertEquals(posterId,saved.get("imageAssetId").asText());
  assertEquals(posterId,saved.get("sources").get(0).get("assetId").asText());
  assertEquals(pdfId,saved.get("sources").get(1).get("assetId").asText());
  mvc.perform(patch("/api/studio/v1/drafts/"+draftId).session(session).header("Origin","http://localhost").header("Idempotency-Key","edit-002").contentType("application/json").content(edit.toString())).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STALE_REVISION"));
  var repeat=mvc.perform(patch("/api/studio/v1/drafts/"+draftId).session(session).header("Origin","http://localhost").header("Idempotency-Key","edit-001").contentType("application/json").content(edit.toString())).andExpect(status().isOk()).andReturn();
  assertEquals(json.readTree(edited.getResponse().getContentAsString()),json.readTree(repeat.getResponse().getContentAsString()));
  mvc.perform(get("/api/studio/v1/drafts").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(draftId));
  mvc.perform(get("/api/studio/v1/drafts/"+draftId+"/revisions/"+revision).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.caption").value(""));
  var photoDraft=json.createObjectNode().put("brief","Photo brief");
  photoDraft.putArray("sources").addObject().put("kind","PHOTO").put("use","ORIGINAL").put("assetId",posterId);
  var photoResponse=mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","photo-draft-001").contentType("application/json").content(photoDraft.toString())).andExpect(status().isCreated()).andReturn();
  var photo=json.readTree(photoResponse.getResponse().getContentAsString());
  assertEquals(posterId,photo.get("imageAssetId").asText());
  var partial=json.createObjectNode().put("revisionId",photo.get("revisionId").asText()).put("brief","Revised brief");
  partial.putObject("overlay").put("title","Concert"); partial.putNull("imageAssetId");
  var partialResponse=mvc.perform(patch("/api/studio/v1/drafts/"+photo.get("id").asText()).session(session).header("Origin","http://localhost").header("Idempotency-Key","photo-edit-001").contentType("application/json").content(partial.toString())).andExpect(status().isOk()).andReturn();
  var partialResult=json.readTree(partialResponse.getResponse().getContentAsString());
  assertEquals("Revised brief",partialResult.path("brief").asText());
  assertEquals("Concert",partialResult.path("overlay").path("title").asText());
  assertFalse(partialResult.has("imageAssetId"));
  assertEquals(posterId,partialResult.path("sources").get(0).path("assetId").asText());
  var docxBytes=new ByteArrayOutputStream();
  try(var docx=new org.apache.poi.xwpf.usermodel.XWPFDocument()) {docx.createParagraph().createRun().setText("Concert schedule");docx.write(docxBytes);}
  var docxUpload=mvc.perform(multipart("/api/studio/v1/assets").file(new MockMultipartFile("file","program.docx","application/vnd.openxmlformats-officedocument.wordprocessingml.document",docxBytes.toByteArray())).session(session).header("Origin","http://localhost").header("Idempotency-Key","docx-upload-001")).andExpect(status().isCreated()).andReturn();
  String docxId=json.readTree(docxUpload.getResponse().getContentAsString()).path("id").asText();
  var docxDraft=json.createObjectNode(); docxDraft.putArray("sources").addObject().put("kind","DOCUMENT").put("assetId",docxId);
  mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","docx-draft-001").contentType("application/json").content(docxDraft.toString())).andExpect(status().isCreated()).andExpect(jsonPath("$.sources[0].assetId").value(docxId));
  var web=json.createObjectNode(); web.putArray("sources").addObject().put("kind","WEB_URL").put("url","https://example.org/info");
  mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","web-draft-001").contentType("application/json").content(web.toString())).andExpect(status().isCreated()).andExpect(jsonPath("$.sources[0].url").value("https://example.org/info"));
  org.mockito.Mockito.verify(extractor).extract(com.globalcodelabs.socialmediaplanner.domain.enums.ContentSourceType.LINK,"https://example.org/info");
  verifyNoInteractions(provider);
 }
}
