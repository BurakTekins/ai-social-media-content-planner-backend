package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.application.service.GenerationBudgetPolicy;
import com.globalcodelabs.socialmediaplanner.domain.enums.AiCapability;
import com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.*;
import com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(classes={StudioGenerationHttpTest.Config.class,StudioLiveBudgetHttpTest.LiveConfig.class},properties={"spring.config.location=optional:classpath:/test-isolated.properties","spring.jpa.hibernate.ddl-auto=validate","studio.enabled=true","studio.password=test-password","studio.origin=http://localhost","studio.generation.provider=openai","studio.generation.model=fixture","studio.generation.brand=pilot","studio.generation.worker.enabled=true","studio.generation.live.enabled=true","studio.generation.live.clip-reservation-micros=500000"})
@Testcontainers
class StudioLiveBudgetHttpTest {
 @Container static final PostgreSQLContainer<?> db=new PostgreSQLContainer<>("postgres:16-alpine");
 @DynamicPropertySource static void database(DynamicPropertyRegistry p){p.add("spring.datasource.url",db::getJdbcUrl);p.add("spring.datasource.username",db::getUsername);p.add("spring.datasource.password",db::getPassword);}
 @TestConfiguration @Import({StudioLiveGenerationWorker.class,StudioLiveClipWorker.class}) static class LiveConfig {
  @Bean @Primary AiProviderProperties liveProperties(){var p=new AiProviderProperties();p.setMode(IntegrationMode.REAL);p.setConnectTimeout(Duration.ofSeconds(5));p.setReadTimeout(Duration.ofSeconds(5));return p;}
 }
 @Autowired JdbcTemplate jdbc; @Autowired ObjectMapper json; @Autowired StudioService service;
 @Autowired StudioQuoteStore quotes; @Autowired StudioJobStore jobs; @Autowired StudioLiveGenerationWorker worker;
 @Autowired StudioLiveClipWorker clipWorker; @Autowired StudioSceneStore scenes; @Autowired StudioAssetStore assets;
 @MockitoBean StudioGeminiFrameVideoClient clipProvider; @MockitoBean AiProviderFactory factory; @MockitoBean AiProviderClient provider; @MockitoBean GenerationBudgetPolicy policy; @MockitoBean DefaultSourceTextExtractor extractor;
 @org.junit.jupiter.api.BeforeEach void cleanPriorJobs() {
  jdbc.update("DELETE FROM studio_provider_evidence");
  jdbc.update("DELETE FROM studio_job");
  jdbc.update("UPDATE studio_budget SET reserved_micros=0,spent_micros=0 WHERE brand_key='pilot'");
 }

 @Test void successfulJobsKeepBudgetAllowanceButDoNotBlockNextJob() {
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros,reserved_micros,spent_micros) VALUES ('pilot',5000,0,0) ON CONFLICT (brand_key) DO UPDATE SET limit_micros=5000,reserved_micros=0,spent_micros=0");
  when(factory.supports("openai",AiCapability.TEXT)).thenReturn(true);when(factory.resolve("openai")).thenReturn(provider);
  var z=BigDecimal.ZERO;when(policy.estimate(any())).thenReturn(new GenerationBudgetPolicy.Estimate(new BigDecimal("0.002500"),z,z,z,z,100,50,z,z,"fixture-price","none","none",z,z,z,z,null,null));
  when(provider.generate(any())).thenReturn(new AiGenerationResult(AiCapability.TEXT,"openai","fixture","response-1",null,"{\"text\":\"First caption\",\"hashtags\":[]}"),new AiGenerationResult(AiCapability.TEXT,"openai","fixture","response-2",null,"{\"scenes\":[{\"description\":\"Scene\",\"durationSeconds\":5,\"overlayText\":\"\"}]}"));
  var create=json.createObjectNode().put("brief","event");create.putArray("sources");var draft=service.create("live-draft-001",create);UUID id=UUID.fromString(draft.path("id").asText());
  var first=quotes.quoteCaption(id,"live-quote-001",json.createObjectNode().put("revisionId",draft.path("revisionId").asText()).put("step","CAPTION"));
  var firstInput=json.createObjectNode().put("quoteId",first.path("id").asText());var job1=jobs.accept(id,"live-job-001",firstInput,step->true,"REAL");
  assertEquals(job1.path("id").asText(),jobs.accept(id,"live-job-001",firstInput,step->true,"REAL").path("id").asText());
  worker.run();var result1=jobs.read(UUID.fromString(job1.path("id").asText()));assertEquals("SUCCEEDED",result1.path("state").asText());
  assertEquals(2500L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  var second=quotes.quoteCaption(id,"live-quote-002",json.createObjectNode().put("revisionId",result1.path("resultRevisionId").asText()).put("step","STORYBOARD"));
  var job2=jobs.accept(id,"live-job-002",json.createObjectNode().put("quoteId",second.path("id").asText()),step->true,"REAL");
  worker.run();var result2=jobs.read(UUID.fromString(job2.path("id").asText()));assertEquals("SUCCEEDED",result2.path("state").asText());
  assertEquals(5000L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  assertEquals(0L,jdbc.queryForObject("SELECT spent_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM studio_provider_evidence e JOIN studio_job j ON j.id=e.job_id WHERE j.draft_id=? AND e.reconciled_at IS NULL",Integer.class,id));
  var third=quotes.quoteCaption(id,"live-quote-003",json.createObjectNode().put("revisionId",result2.path("resultRevisionId").asText()).put("step","CAPTION"));
  var error=assertThrows(StudioReservationStore.ReservationException.class,()->jobs.accept(id,"live-job-003",json.createObjectNode().put("quoteId",third.path("id").asText()),step->true,"REAL"));assertEquals("BUDGET_EXCEEDED",error.code());
  verify(provider,times(2)).generate(any());
  System.out.println("SIMULATED_LIVE_JOB_IDS="+job1.path("id").asText()+","+job2.path("id").asText()+" STATES=SUCCEEDED,SUCCEEDED RESERVED_MICROS=2500,5000 SPENT_MICROS=0");
 }
 @Test void successfulTextJobDoesNotBlockAnApprovedClipJob() throws Exception {
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES ('pilot',600000) ON CONFLICT (brand_key) DO UPDATE SET limit_micros=600000,reserved_micros=0,spent_micros=0");
  when(factory.supports("openai",AiCapability.TEXT)).thenReturn(true);when(factory.supports("gemini",AiCapability.VIDEO)).thenReturn(true);when(factory.resolve("openai")).thenReturn(provider);
  var z=BigDecimal.ZERO;when(policy.estimate(any())).thenReturn(new GenerationBudgetPolicy.Estimate(new BigDecimal("0.002500"),z,z,z,z,100,50,z,z,"fixture-price","none","none",z,z,z,z,null,null));
  when(provider.generate(any())).thenReturn(new AiGenerationResult(AiCapability.TEXT,"openai","fixture","text-response",null,"{\"text\":\"Caption\",\"hashtags\":[]}"));
  var input=json.createObjectNode().put("brief","concert");input.putArray("sources");var draft=service.create("clip-draft-001",input);UUID id=UUID.fromString(draft.path("id").asText());
  var q1=quotes.quoteCaption(id,"clip-text-quote-001",json.createObjectNode().put("revisionId",draft.path("revisionId").asText()).put("step","CAPTION"));
  var j1=jobs.accept(id,"clip-text-job-001",json.createObjectNode().put("quoteId",q1.path("id").asText()),step->true,"REAL");worker.run();
  var first=jobs.read(UUID.fromString(j1.path("id").asText()));assertEquals("SUCCEEDED",first.path("state").asText());
  UUID board=scenes.replaceStoryboard(id,UUID.fromString(first.path("resultRevisionId").asText()),java.util.List.of(new StudioSceneStore.StoryboardScene("Opening",5,"")));
  var scene=scenes.list(id,board).get(0);var imageOut=new java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(8,8,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",imageOut);
  UUID image=assets.store("frame.png","image/png",imageOut.toByteArray());UUID sceneId=UUID.fromString(scene.path("id").asText()),sceneRev=UUID.fromString(scene.path("sceneRevisionId").asText());
  UUID framed=scenes.attachFrame(id,board,sceneId,sceneRev,image);var frame=scenes.list(id,framed).get(0).path("frames").get(0);
  var approval=scenes.approve(id,"clip-frame-approve-001",json.createObjectNode().put("sceneId",sceneId.toString()).put("sceneRevisionId",sceneRev.toString()).put("frameId",frame.path("id").asText()));
  var clipInput=json.createObjectNode().put("revisionId",framed.toString()).put("step","CLIP").put("sceneId",sceneId.toString()).put("sceneRevisionId",sceneRev.toString()).put("frameId",frame.path("id").asText()).put("approvalId",approval.path("approvalId").asText());
  var clipQuote=quotes.quoteCaption(id,"clip-quote-001",clipInput);var clipJob=jobs.accept(id,"clip-job-001",json.createObjectNode().put("quoteId",clipQuote.path("id").asText()),step->true,"REAL");
  var dir=java.nio.file.Files.createTempDirectory("studio-clip-fixture");var video=dir.resolve("fixture.mp4");
  var process=new ProcessBuilder("ffmpeg","-v","error","-f","lavfi","-i","color=c=blue:s=32x48:r=10","-t","1","-c:v","libx264","-pix_fmt","yuv420p","-y",video.toString()).start();
  assertTrue(process.waitFor(30,java.util.concurrent.TimeUnit.SECONDS));assertEquals(0,process.exitValue());
  when(clipProvider.generate(anyString(),anyString(),anyInt(),anyString(),any())).thenReturn(new StudioGeminiFrameVideoClient.Result("clip-response",java.nio.file.Files.readAllBytes(video),json.createObjectNode(),null));
  clipWorker.run();assertEquals("SUCCEEDED",jobs.read(UUID.fromString(clipJob.path("id").asText())).path("state").asText());
  assertEquals(502500L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  verify(clipProvider,times(1)).generate(anyString(),anyString(),anyInt(),anyString(),any());
  System.out.println("SIMULATED_CLIP_JOB_IDS="+j1.path("id").asText()+","+clipJob.path("id").asText()+" STATES=SUCCEEDED,SUCCEEDED RESERVED_MICROS=2500,502500");
 }
 @Test void ambiguousProviderCallIsNotRetriedAndAllowanceRemainsReserved() {
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES ('pilot',10000) ON CONFLICT (brand_key) DO UPDATE SET limit_micros=10000");
  when(factory.supports("openai",AiCapability.TEXT)).thenReturn(true);when(factory.resolve("openai")).thenReturn(provider);
  var z=BigDecimal.ZERO;when(policy.estimate(any())).thenReturn(new GenerationBudgetPolicy.Estimate(new BigDecimal("0.002500"),z,z,z,z,100,50,z,z,"fixture-price","none","none",z,z,z,z,null,null));
  when(provider.generate(any())).thenThrow(new IllegalStateException("simulated response timeout"));
  var input=json.createObjectNode().put("brief","concert");input.putArray("sources");var draft=service.create("uncertain-draft-001",input);UUID id=UUID.fromString(draft.path("id").asText());
  var q1=quotes.quoteCaption(id,"uncertain-quote-001",json.createObjectNode().put("revisionId",draft.path("revisionId").asText()).put("step","CAPTION"));
  var j1=jobs.accept(id,"uncertain-job-001",json.createObjectNode().put("quoteId",q1.path("id").asText()),step->true,"REAL");
  worker.run();worker.run();assertEquals("REVIEW_REQUIRED",jobs.read(UUID.fromString(j1.path("id").asText())).path("state").asText());
  assertEquals(2500L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  var q2=quotes.quoteCaption(id,"uncertain-quote-002",json.createObjectNode().put("revisionId",draft.path("revisionId").asText()).put("step","CAPTION"));
  var j2=jobs.accept(id,"uncertain-job-002",json.createObjectNode().put("quoteId",q2.path("id").asText()),step->true,"REAL");worker.run();
  assertEquals("QUEUED",jobs.read(UUID.fromString(j2.path("id").asText())).path("state").asText());
  assertEquals(5000L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));verify(provider,times(1)).generate(any());
 }
}
