package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.application.service.GenerationBudgetPolicy;
import com.globalcodelabs.socialmediaplanner.domain.enums.AiCapability;
import com.globalcodelabs.socialmediaplanner.domain.model.ApplicationSetting;
import com.globalcodelabs.socialmediaplanner.domain.repository.ApplicationSettingRepository;
import com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.*;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import java.math.BigDecimal;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes=StudioGenerationHttpTest.Config.class,properties={"spring.config.location=optional:classpath:/test-isolated.properties","spring.jpa.hibernate.ddl-auto=validate","studio.enabled=true","studio.password=test-password","studio.origin=http://localhost","studio.generation.provider=openai","studio.generation.model=fixture","studio.generation.brand=pilot","studio.generation.worker.enabled=true","studio.generation.mock-clip-estimate-micros=1000"})
@AutoConfigureMockMvc @Testcontainers
class StudioGenerationHttpTest {
 @Container static final PostgreSQLContainer<?> db=new PostgreSQLContainer<>("postgres:16-alpine");
 @DynamicPropertySource static void database(DynamicPropertyRegistry p){p.add("spring.datasource.url",db::getJdbcUrl);p.add("spring.datasource.username",db::getUsername);p.add("spring.datasource.password",db::getPassword);}
 @Configuration(proxyBeanMethods=false) @EnableAutoConfiguration @EntityScan(basePackageClasses=ApplicationSetting.class) @EnableJpaRepositories(basePackageClasses=ApplicationSettingRepository.class)
 @Import({DraftRevisionStore.class,StudioSceneStore.class,StudioAssetStore.class,StudioAssetValidator.class,StudioIdempotency.class,StudioService.class,StudioController.class,StudioQuoteStore.class,StudioReservationStore.class,StudioJobStore.class,StudioGenerationController.class,StudioMockClipRenderer.class,StudioCaptionWorker.class})
 static class Config { @Bean AiProviderProperties aiProperties(){var p=new AiProviderProperties();p.setMode(IntegrationMode.MOCK);p.setConnectTimeout(java.time.Duration.ofSeconds(5));p.setReadTimeout(java.time.Duration.ofSeconds(5));return p;} }
 @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc; @Autowired StudioCaptionWorker worker; @Autowired StudioSceneStore scenes;
 @MockitoBean AiProviderFactory factory; @MockitoBean AiProviderClient provider; @MockitoBean GenerationBudgetPolicy policy; @MockitoBean DefaultSourceTextExtractor extractor;

 @Test void quoteAcceptRunAndRetryThroughHttp() throws Exception {
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES ('pilot',100000) ON CONFLICT (brand_key) DO UPDATE SET limit_micros=100000,reserved_micros=0,spent_micros=0");
  when(factory.supports("openai",AiCapability.TEXT)).thenReturn(true); when(factory.resolve("openai")).thenReturn(provider);
  var z=BigDecimal.ZERO;
  when(policy.estimate(any())).thenReturn(new GenerationBudgetPolicy.Estimate(new BigDecimal("0.002500"),z,z,z,z,100,50,z,z,"fixture-price","none","none",z,z,z,z,null,null));
  when(provider.generate(any())).thenReturn(new AiGenerationResult(AiCapability.TEXT,"openai","fixture",null,null,"{\"text\":\"Ready caption\",\"hashtags\":[]}"));
  var login=mvc.perform(post("/api/studio/v1/session").header("Origin","http://localhost").contentType("application/json").content("{\"password\":\"test-password\"}")).andExpect(status().isOk()).andReturn();
  var session=(MockHttpSession)login.getRequest().getSession(false);
  var create=json.createObjectNode().put("brief","Write about the concert"); create.putArray("sources").addObject().put("kind","TEXT").put("text","Saturday 21:00");
  var created=mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","create-job-001").contentType("application/json").content(create.toString())).andExpect(status().isCreated()).andReturn();
  var draft=json.readTree(created.getResponse().getContentAsString()); String id=draft.path("id").asText(); String revision=draft.path("revisionId").asText();
  var quote=json.createObjectNode().put("revisionId",revision).put("step","CAPTION").put("instruction","Short");
  var quoted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/quotes").session(session).header("Origin","http://localhost").header("Idempotency-Key","quote-job-001").contentType("application/json").content(quote.toString())).andExpect(status().isCreated()).andReturn();
  var q=json.readTree(quoted.getResponse().getContentAsString()); assertEquals(2500,q.path("estimate").path("amountMicros").asLong());
  var request=json.createObjectNode().put("quoteId",q.path("id").asText());
  var accepted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/jobs").session(session).header("Origin","http://localhost").header("Idempotency-Key","accept-job-001").contentType("application/json").content(request.toString())).andExpect(status().isAccepted()).andReturn();
  var job=json.readTree(accepted.getResponse().getContentAsString()); assertEquals("QUEUED",job.path("state").asText());
  mvc.perform(post("/api/studio/v1/drafts/"+id+"/jobs").session(session).header("Origin","http://localhost").header("Idempotency-Key","accept-job-001").contentType("application/json").content(request.toString())).andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(job.path("id").asText()));
  worker.run(); worker.run();
  var completed=mvc.perform(get("/api/studio/v1/jobs/"+job.path("id").asText()).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("SUCCEEDED")).andReturn();
  var result=json.readTree(completed.getResponse().getContentAsString()); assertNotEquals(revision,result.path("resultRevisionId").asText());
  mvc.perform(get("/api/studio/v1/drafts/"+id).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.caption").value("Ready caption"));
  assertEquals(0L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  assertEquals(0L,jdbc.queryForObject("SELECT spent_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  verify(provider,times(1)).generate(argThat(r->r.prompt().contains("Saturday 21:00")));
 }
 @Test void changedCaptionBeforeWorkerFinishesIsNotOverwritten() throws Exception {
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES ('pilot',100000) ON CONFLICT (brand_key) DO UPDATE SET limit_micros=100000,reserved_micros=0,spent_micros=0");
  when(factory.supports("openai",AiCapability.TEXT)).thenReturn(true); when(factory.resolve("openai")).thenReturn(provider);
  var z=BigDecimal.ZERO;
  when(policy.estimate(any())).thenReturn(new GenerationBudgetPolicy.Estimate(new BigDecimal("0.002500"),z,z,z,z,100,50,z,z,"fixture-price","none","none",z,z,z,z,null,null));
  when(provider.generate(any())).thenReturn(new AiGenerationResult(AiCapability.TEXT,"openai","fixture",null,null,"{\"text\":\"Old output\",\"hashtags\":[]}"));
  var login=mvc.perform(post("/api/studio/v1/session").header("Origin","http://localhost").contentType("application/json").content("{\"password\":\"test-password\"}")).andExpect(status().isOk()).andReturn();
  var session=(MockHttpSession)login.getRequest().getSession(false);
  var create=json.createObjectNode().put("brief","Concert");create.putArray("sources");
  var created=mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","stale-create-001").contentType("application/json").content(create.toString())).andExpect(status().isCreated()).andReturn();
  var draft=json.readTree(created.getResponse().getContentAsString());String id=draft.path("id").asText();String revision=draft.path("revisionId").asText();
  var quote=json.createObjectNode().put("revisionId",revision).put("step","CAPTION");
  var quoted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/quotes").session(session).header("Origin","http://localhost").header("Idempotency-Key","stale-quote-001").contentType("application/json").content(quote.toString())).andExpect(status().isCreated()).andReturn();
  var request=json.createObjectNode().put("quoteId",json.readTree(quoted.getResponse().getContentAsString()).path("id").asText());
  var accepted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/jobs").session(session).header("Origin","http://localhost").header("Idempotency-Key","stale-accept-001").contentType("application/json").content(request.toString())).andExpect(status().isAccepted()).andReturn();
  var edit=json.createObjectNode().put("revisionId",revision).put("caption","My edit");
  mvc.perform(patch("/api/studio/v1/drafts/"+id).session(session).header("Origin","http://localhost").header("Idempotency-Key","stale-edit-001").contentType("application/json").content(edit.toString())).andExpect(status().isOk());
  worker.run();
  String jobId=json.readTree(accepted.getResponse().getContentAsString()).path("id").asText();
  mvc.perform(get("/api/studio/v1/jobs/"+jobId).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("FAILED")).andExpect(jsonPath("$.errorCode").value("STALE_REVISION"));
  mvc.perform(get("/api/studio/v1/drafts/"+id).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.caption").value("My edit"));
  assertEquals(0L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  verify(provider,never()).generate(any());
 }

 @Test void storyboardJobCreatesScenesWithoutChangingCaption() throws Exception {
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES ('pilot',100000) ON CONFLICT (brand_key) DO UPDATE SET limit_micros=100000,reserved_micros=0,spent_micros=0");
  when(factory.supports("openai",AiCapability.TEXT)).thenReturn(true); when(factory.resolve("openai")).thenReturn(provider);
  var z=BigDecimal.ZERO;
  when(policy.estimate(any())).thenReturn(new GenerationBudgetPolicy.Estimate(new BigDecimal("0.002500"),z,z,z,z,100,50,z,z,"fixture-price","none","none",z,z,z,z,null,null));
  when(provider.generate(any())).thenReturn(new AiGenerationResult(AiCapability.TEXT,"openai","fixture",null,null,"{\"scenes\":[{\"description\":\"Stage lights\",\"durationSeconds\":5,\"overlayText\":\"Tonight\"},{\"description\":\"Audience\",\"durationSeconds\":4,\"overlayText\":\"\"}]}"));
  var login=mvc.perform(post("/api/studio/v1/session").header("Origin","http://localhost").contentType("application/json").content("{\"password\":\"test-password\"}")).andExpect(status().isOk()).andReturn();
  var session=(MockHttpSession)login.getRequest().getSession(false);
  var created=mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","story-create-001").contentType("application/json").content("{\"brief\":\"Concert\",\"sources\":[]}")).andExpect(status().isCreated()).andReturn();
  var draft=json.readTree(created.getResponse().getContentAsString()); String id=draft.path("id").asText();
  var quote=json.createObjectNode().put("revisionId",draft.path("revisionId").asText()).put("step","STORYBOARD");
  var quoted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/quotes").session(session).header("Origin","http://localhost").header("Idempotency-Key","story-quote-001").contentType("application/json").content(quote.toString())).andExpect(status().isCreated()).andReturn();
  var request=json.createObjectNode().put("quoteId",json.readTree(quoted.getResponse().getContentAsString()).path("id").asText());
  var accepted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/jobs").session(session).header("Origin","http://localhost").header("Idempotency-Key","story-job-001").contentType("application/json").content(request.toString())).andExpect(status().isAccepted()).andReturn();
  worker.run();
  var job=json.readTree(accepted.getResponse().getContentAsString());
  mvc.perform(get("/api/studio/v1/jobs/"+job.path("id").asText()).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("SUCCEEDED"));
  mvc.perform(get("/api/studio/v1/drafts/"+id).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.scenes[0].description").value("Stage lights")).andExpect(jsonPath("$.caption").value(""));
  verify(provider,times(1)).generate(argThat(r->r.prompt().startsWith("STUDIO_STORYBOARD:")));
  var sceneResponse=mvc.perform(get("/api/studio/v1/drafts/"+id).session(session)).andReturn();
  var withScenes=json.readTree(sceneResponse.getResponse().getContentAsString()); var scene=withScenes.path("scenes").get(0);
  when(factory.supports("openai",AiCapability.IMAGE)).thenReturn(true);
  var bytes=new java.io.ByteArrayOutputStream(); javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(8,8,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",bytes);
  when(provider.generate(argThat(r->r.capability()==AiCapability.IMAGE))).thenReturn(new AiGenerationResult(AiCapability.IMAGE,"openai","fixture",null,null,"data:image/png;base64,"+java.util.Base64.getEncoder().encodeToString(bytes.toByteArray())));
  var frameQuote=json.createObjectNode().put("revisionId",withScenes.path("revisionId").asText()).put("step","KEYFRAME").put("sceneId",scene.path("id").asText()).put("sceneRevisionId",scene.path("sceneRevisionId").asText());
  var frameQuoted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/quotes").session(session).header("Origin","http://localhost").header("Idempotency-Key","frame-quote-001").contentType("application/json").content(frameQuote.toString())).andExpect(status().isCreated()).andReturn();
  var frameJob=json.createObjectNode().put("quoteId",json.readTree(frameQuoted.getResponse().getContentAsString()).path("id").asText());
  var frameAccepted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/jobs").session(session).header("Origin","http://localhost").header("Idempotency-Key","frame-job-001").contentType("application/json").content(frameJob.toString())).andExpect(status().isAccepted()).andReturn();
  worker.run();
  mvc.perform(get("/api/studio/v1/jobs/"+json.readTree(frameAccepted.getResponse().getContentAsString()).path("id").asText()).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("SUCCEEDED"));
  var framed=mvc.perform(get("/api/studio/v1/drafts/"+id).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.scenes[0].frames[0].assetId").exists()).andReturn();
  var framedDraft=json.readTree(framed.getResponse().getContentAsString()); var framedScene=framedDraft.path("scenes").get(0); var frame=framedScene.path("frames").get(0);
  var approvalInput=json.createObjectNode().put("sceneId",framedScene.path("id").asText()).put("sceneRevisionId",framedScene.path("sceneRevisionId").asText()).put("frameId",frame.path("id").asText());
  var approved=scenes.approve(java.util.UUID.fromString(id),"approve-frame-001",approvalInput);
  var clipQuote=json.createObjectNode().put("revisionId",framedDraft.path("revisionId").asText()).put("step","CLIP").put("sceneId",framedScene.path("id").asText()).put("sceneRevisionId",framedScene.path("sceneRevisionId").asText()).put("frameId",frame.path("id").asText()).put("approvalId",approved.path("approvalId").asText());
  var clipQuoted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/quotes").session(session).header("Origin","http://localhost").header("Idempotency-Key","clip-quote-001").contentType("application/json").content(clipQuote.toString())).andExpect(status().isCreated()).andReturn();
  var clipRequest=json.createObjectNode().put("quoteId",json.readTree(clipQuoted.getResponse().getContentAsString()).path("id").asText());
  var clipAccepted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/jobs").session(session).header("Origin","http://localhost").header("Idempotency-Key","clip-job-001").contentType("application/json").content(clipRequest.toString())).andExpect(status().isAccepted()).andReturn();
  String clipJobId=json.readTree(clipAccepted.getResponse().getContentAsString()).path("id").asText();
  mvc.perform(post("/api/studio/v1/drafts/"+id+"/jobs").session(session).header("Origin","http://localhost").header("Idempotency-Key","clip-job-001").contentType("application/json").content(clipRequest.toString())).andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(clipJobId));
  worker.run(); worker.run();
  mvc.perform(get("/api/studio/v1/jobs/"+clipJobId).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("SUCCEEDED"));
  var beforeOrder=mvc.perform(get("/api/studio/v1/drafts/"+id).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.scenes[0].clipAssetId").exists()).andReturn();
  var beforeJson=json.readTree(beforeOrder.getResponse().getContentAsString());String first=beforeJson.path("scenes").get(0).path("id").asText(),second=beforeJson.path("scenes").get(1).path("id").asText(),clip=beforeJson.path("scenes").get(0).path("clipAssetId").asText();
  var reorder=json.createObjectNode().put("revisionId",beforeJson.path("revisionId").asText());reorder.putArray("sceneOrder").add(second).add(first);
  mvc.perform(patch("/api/studio/v1/drafts/"+id).session(session).header("Origin","http://localhost").header("Idempotency-Key","reorder-001").contentType("application/json").content(reorder.toString())).andExpect(status().isOk()).andExpect(jsonPath("$.scenes[0].id").value(second)).andExpect(jsonPath("$.scenes[1].id").value(first)).andExpect(jsonPath("$.scenes[1].clipAssetId").value(clip));
  verify(provider,times(1)).generate(argThat(r->r.capability()==AiCapability.VIDEO));
 }
 @Test void referencePhotoIsPassedToTheProvider() throws Exception {
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES ('pilot',100000) ON CONFLICT (brand_key) DO UPDATE SET limit_micros=100000,reserved_micros=0,spent_micros=0");
  when(factory.supports("openai",AiCapability.TEXT)).thenReturn(true);when(factory.resolve("openai")).thenReturn(provider);
  var z=BigDecimal.ZERO;when(policy.estimate(any())).thenReturn(new GenerationBudgetPolicy.Estimate(new BigDecimal("0.002500"),z,z,z,z,100,50,z,z,"fixture-price","none","none",z,z,z,z,null,null));
  when(provider.generate(any())).thenReturn(new AiGenerationResult(AiCapability.TEXT,"openai","fixture",null,null,"{\"text\":\"Caption\",\"hashtags\":[]}"));
  var login=mvc.perform(post("/api/studio/v1/session").header("Origin","http://localhost").contentType("application/json").content("{\"password\":\"test-password\"}")).andExpect(status().isOk()).andReturn();
  var session=(MockHttpSession)login.getRequest().getSession(false);
  var bytes=new java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(8,8,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",bytes);
  var upload=mvc.perform(multipart("/api/studio/v1/assets").file(new org.springframework.mock.web.MockMultipartFile("file","reference.png","image/png",bytes.toByteArray())).session(session).header("Origin","http://localhost").header("Idempotency-Key","ref-upload-001")).andExpect(status().isCreated()).andReturn();
  var source=json.createObjectNode().put("kind","PHOTO").put("use","REFERENCE").put("assetId",json.readTree(upload.getResponse().getContentAsString()).path("id").asText());
  var create=json.createObjectNode().put("brief","Concert");create.putArray("sources").add(source);
  var created=mvc.perform(post("/api/studio/v1/drafts").session(session).header("Origin","http://localhost").header("Idempotency-Key","ref-create-001").contentType("application/json").content(create.toString())).andExpect(status().isCreated()).andReturn();
  var draft=json.readTree(created.getResponse().getContentAsString());String id=draft.path("id").asText();
  var quote=json.createObjectNode().put("revisionId",draft.path("revisionId").asText()).put("step","CAPTION");
  var quoted=mvc.perform(post("/api/studio/v1/drafts/"+id+"/quotes").session(session).header("Origin","http://localhost").header("Idempotency-Key","ref-quote-001").contentType("application/json").content(quote.toString())).andExpect(status().isCreated()).andReturn();
  var job=json.createObjectNode().put("quoteId",json.readTree(quoted.getResponse().getContentAsString()).path("id").asText());
  mvc.perform(post("/api/studio/v1/drafts/"+id+"/jobs").session(session).header("Origin","http://localhost").header("Idempotency-Key","ref-job-001").contentType("application/json").content(job.toString())).andExpect(status().isAccepted());
  worker.run();verify(provider,times(1)).generate(argThat(r->r.referenceImages().size()==1 && java.util.Arrays.equals(r.referenceImages().getFirst().bytes(),bytes.toByteArray())));
 }
}
