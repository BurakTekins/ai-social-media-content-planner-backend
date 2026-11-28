package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.application.service.GenerationBudgetPolicy;
import com.globalcodelabs.socialmediaplanner.domain.enums.AiCapability;
import com.globalcodelabs.socialmediaplanner.domain.model.ApplicationSetting;
import com.globalcodelabs.socialmediaplanner.domain.repository.ApplicationSettingRepository;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.math.BigDecimal;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(properties={"spring.config.location=optional:classpath:/test-isolated.properties", "spring.jpa.hibernate.ddl-auto=validate", "studio.generation.provider=openai", "studio.generation.model=fixture", "studio.generation.brand=pilot"})
@AutoConfigureTestDatabase(replace=AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes=StudioQuoteStoreTest.Config.class)
@Testcontainers
class StudioQuoteStoreTest {
 @Container static final PostgreSQLContainer<?> db=new PostgreSQLContainer<>("postgres:16-alpine");
 @DynamicPropertySource static void database(DynamicPropertyRegistry p){p.add("spring.datasource.url",db::getJdbcUrl);p.add("spring.datasource.username",db::getUsername);p.add("spring.datasource.password",db::getPassword);}
 @Configuration(proxyBeanMethods=false) @EnableAutoConfiguration @EntityScan(basePackageClasses=ApplicationSetting.class) @EnableJpaRepositories(basePackageClasses=ApplicationSettingRepository.class)
 @Import({StudioQuoteStore.class,StudioIdempotency.class,StudioReservationStore.class,StudioJobStore.class,DraftRevisionStore.class}) static class Config { @Bean ObjectMapper objectMapper(){return new ObjectMapper();} }
 @Autowired StudioQuoteStore quotes; @Autowired StudioJobStore jobs; @Autowired JdbcTemplate jdbc; @Autowired ObjectMapper json;
 @MockitoBean com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderProperties providerProperties; @MockitoBean GenerationBudgetPolicy policy; @MockitoBean AiProviderFactory providers; @MockitoBean StudioAssetStore assets; @MockitoBean com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor extractor;

 @org.junit.jupiter.api.BeforeEach void defaultProviderMode(){when(providerProperties.getMode()).thenReturn(com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode.MOCK);}

 @Test void captionQuotePinsRevisionPricingAndModelAndDoesNotCharge() {
  var draft=UUID.randomUUID(); var revision=UUID.randomUUID();
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES ('pilot',100000)");
  jdbc.update("INSERT INTO studio_draft(id,current_revision_id) VALUES (?,?)",draft,revision);
  jdbc.update("INSERT INTO studio_draft_revision(id,draft_id,brief,sources,caption,overlay) VALUES (?,?,'brief','[]','', '{}')",revision,draft);
  when(providers.supports("openai",AiCapability.TEXT)).thenReturn(true);
  var zero=BigDecimal.ZERO;
  when(policy.estimate(any())).thenReturn(new GenerationBudgetPolicy.Estimate(new BigDecimal("0.002500"),zero,zero,zero,zero,100,50,zero,zero,"fixture-price","none","none",zero,zero,zero,zero,null,null));
  var input=json.createObjectNode().put("revisionId",revision.toString()).put("step","CAPTION").put("instruction","Short");
  var first=quotes.quoteCaption(draft,"quote-key-001",input);
  when(providers.supports("openai",AiCapability.TEXT)).thenReturn(false);
  var reordered=json.createObjectNode().put("instruction","Short").put("step","CAPTION").put("revisionId",revision.toString());
  var repeat=quotes.quoteCaption(draft,"quote-key-001",reordered);
  assertEquals(first,repeat);
  assertEquals(2500,first.path("estimate").path("amountMicros").asLong());
  assertEquals("USD",first.path("estimate").path("currency").asText());
  assertTrue(first.path("priceVersion").asText().startsWith("fixture-price:"));
  assertEquals(first.path("priceVersion").asText(),jdbc.queryForObject("SELECT price_version FROM studio_quote WHERE id=?",String.class,UUID.fromString(first.path("id").asText())));
  assertTrue(jdbc.queryForObject("SELECT prompt_snapshot FROM studio_quote WHERE id=?",String.class,UUID.fromString(first.path("id").asText())).contains("Short"));
  String snapshot=jdbc.queryForObject("SELECT prompt_snapshot FROM studio_quote WHERE id=?",String.class,UUID.fromString(first.path("id").asText()));
  assertTrue(snapshot.indexOf("Return only a JSON object") < snapshot.indexOf("Source context:"));
  assertEquals("fixture",jdbc.queryForObject("SELECT model FROM studio_quote WHERE id=?",String.class,UUID.fromString(first.path("id").asText())));
  assertEquals(0L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  assertEquals(0L,jdbc.queryForObject("SELECT spent_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  var accepted=jobs.accept(draft,"accept-key-001",json.createObjectNode().put("quoteId",first.path("id").asText()));
  var replay=jobs.accept(draft,"accept-key-001",json.createObjectNode().put("quoteId",first.path("id").asText()));
  assertEquals(accepted,replay);
  assertEquals("QUEUED",accepted.path("state").asText());
  assertEquals("ESTIMATE",accepted.path("costs").get(0).path("kind").asText());
  assertEquals(2500L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM studio_job WHERE draft_id=?",Integer.class,draft));
  assertEquals(0L,jdbc.queryForObject("SELECT spent_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  verify(policy,times(1)).estimate(any()); verify(providers,never()).resolve(anyString());
  var changed=input.deepCopy().put("instruction","Different");
  assertThrows(StudioIdempotency.ConflictException.class,()->quotes.quoteCaption(draft,"quote-key-001",changed));
 }
 @Test void staleRevisionIsRejectedBeforeEstimate() {
  var draft=UUID.randomUUID(); var current=UUID.randomUUID(); var previous=UUID.randomUUID();
  jdbc.update("INSERT INTO studio_draft(id,current_revision_id) VALUES (?,?)",draft,current);
  jdbc.update("INSERT INTO studio_draft_revision(id,draft_id,brief,sources,caption,overlay) VALUES (?,?,'brief','[]','', '{}')",current,draft);
  when(providers.supports("openai",AiCapability.TEXT)).thenReturn(true);
  var input=json.createObjectNode().put("revisionId",previous.toString()).put("step","CAPTION");
  var error=assertThrows(DraftRevision.StaleRevisionException.class,()->quotes.quoteCaption(draft,"quote-stale-001",input));
  assertEquals(current,error.currentRevisionId());
  verifyNoInteractions(policy);
 }

 @Test void providerInvoiceSettlementIsAtomicAndCannotBeAppliedTwice() {
  var draft=UUID.randomUUID();var revision=UUID.randomUUID();var quote=UUID.randomUUID();var job=UUID.randomUUID();
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros,reserved_micros) VALUES ('reconcile-test',100000,5000)");
  jdbc.update("INSERT INTO studio_draft(id,current_revision_id) VALUES (?,?)",draft,revision);
  jdbc.update("INSERT INTO studio_draft_revision(id,draft_id,brief,sources,caption,overlay) VALUES (?,?,'brief','[]','','{}')",revision,draft);
  jdbc.update("INSERT INTO studio_quote(id,draft_id,revision_id,brand_key,step,input,provider,model,amount_micros,price_version,expires_at) VALUES (?,?,?,'reconcile-test','CLIP','{}','gemini','gemini-omni-1.2-flash',5000,'fixture',now()+interval '1 hour')",quote,draft,revision);
  jdbc.update("INSERT INTO studio_job(id,draft_id,quote_id,state,reserved_micros) VALUES (?,?,?,'REVIEW_REQUIRED',5000)",job,draft,quote);
  jdbc.update("INSERT INTO studio_provider_evidence(job_id,interaction_id,usage) VALUES (?,'interaction-1','{}')",job);
  jdbc.query("SELECT studio_reconcile_provider_job(?,?,'invoice-123')",rs->{},job,4100L);
  assertEquals(0L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='reconcile-test'",Long.class));
  assertEquals(4100L,jdbc.queryForObject("SELECT spent_micros FROM studio_budget WHERE brand_key='reconcile-test'",Long.class));
  var result=jobs.read(job);assertEquals("RECONCILED",result.path("costs").get(1).path("kind").asText());
  assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc.query("SELECT studio_reconcile_provider_job(?,?,'invoice-123')",rs->{},job,4100L));
 }
 @Test void mockQuoteCannotBeAcceptedAsALiveJob() {
  var draft=UUID.randomUUID();var revision=UUID.randomUUID();
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES ('pilot',100000)");
  jdbc.update("INSERT INTO studio_draft(id,current_revision_id) VALUES (?,?)",draft,revision);
  jdbc.update("INSERT INTO studio_draft_revision(id,draft_id,brief,sources,caption,overlay) VALUES (?,?,'brief','[]','','{}')",revision,draft);
  when(providers.supports("openai",AiCapability.TEXT)).thenReturn(true); var zero=BigDecimal.ZERO;
  when(policy.estimate(any())).thenReturn(new GenerationBudgetPolicy.Estimate(new BigDecimal("0.002500"),zero,zero,zero,zero,100,50,zero,zero,"fixture-price","none","none",zero,zero,zero,zero,null,null));
  var input=json.createObjectNode().put("revisionId",revision.toString()).put("step","CAPTION");var quote=quotes.quoteCaption(draft,"mode-quote-001",input);
  var request=json.createObjectNode().put("quoteId",quote.path("id").asText());
  assertThrows(IllegalStateException.class,()->jobs.accept(draft,"mode-accept-001",request,step->true,"REAL"));
  assertEquals(0L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key='pilot'",Long.class));
  assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM studio_job WHERE draft_id=?",Integer.class,draft));
 }
 @Test void unsupportedLiveProviderCannotSilentlyIgnoreReferencePhoto() {
  when(providerProperties.getMode()).thenReturn(com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode.REAL);
  when(providers.supports("openai",AiCapability.TEXT)).thenReturn(true);
  var draft=UUID.randomUUID();var revision=UUID.randomUUID();var image=UUID.randomUUID();
  jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES ('pilot',100000)");
  jdbc.update("INSERT INTO studio_draft(id,current_revision_id) VALUES (?,?)",draft,revision);
  var sources=json.createArrayNode();sources.addObject().put("kind","PHOTO").put("use","REFERENCE").put("assetId",image.toString());
  jdbc.update("INSERT INTO studio_draft_revision(id,draft_id,brief,sources,caption,overlay) VALUES (?,?,'brief',CAST(? AS jsonb),'','{}')",revision,draft,sources.toString());
  var input=json.createObjectNode().put("revisionId",revision.toString()).put("step","CAPTION");
  assertThrows(IllegalArgumentException.class,()->quotes.quoteCaption(draft,"reference-quote-001",input));
  assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM studio_quote WHERE draft_id=?",Integer.class,draft));
 }
}
