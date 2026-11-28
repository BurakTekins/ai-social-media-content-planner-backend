package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.domain.model.ApplicationSetting;
import com.globalcodelabs.socialmediaplanner.domain.repository.ApplicationSettingRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest(properties = {"spring.config.location=optional:classpath:/test-isolated.properties", "spring.jpa.hibernate.ddl-auto=validate", "spring.flyway.baseline-on-migrate=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = DraftRevisionStoreTest.Config.class)
@Testcontainers
class DraftRevisionStoreTest {
    @Container static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", postgres::getJdbcUrl);
        properties.add("spring.datasource.username", postgres::getUsername);
        properties.add("spring.datasource.password", postgres::getPassword);
    }
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = ApplicationSetting.class)
    @EnableJpaRepositories(basePackageClasses = ApplicationSettingRepository.class)
    @Import({DraftRevisionStore.class, StudioIdempotency.class})
    static class Config { @Bean ObjectMapper objectMapper() { return new ObjectMapper(); } }

    @Autowired DraftRevisionStore store;
    @Autowired JdbcTemplate jdbc;
    @Autowired StudioIdempotency idempotency;
    @Autowired ObjectMapper mapper;

    @Test void captionIsPersistedWithoutChangingPosterAndStaleEditIsRejected() {
        UUID poster = UUID.randomUUID();
        jdbc.update("INSERT INTO studio_asset(id,mime_type,original_filename,content) VALUES (?,?,?,?)", poster, "image/png", "poster.png", new byte[] {1});
        UUID draftId = UUID.randomUUID();
        var sources = mapper.createArrayNode();
        sources.addObject().put("kind", "CANVA").put("assetId", poster.toString());
        var initial = new DraftRevision(UUID.randomUUID(), "brief", sources, "old", mapper.createObjectNode(), poster);
        store.create(draftId, initial);
        var changed = store.editCaption(draftId, initial.id(), "new");
        var reopened = store.read(draftId);
        assertEquals(changed.id(), reopened.id());
        assertEquals("new", reopened.caption());
        assertEquals(poster, reopened.imageAssetId());
        assertEquals(initial.sources(), reopened.sources());
        assertThrows(DraftRevision.StaleRevisionException.class, () -> store.editCaption(draftId, initial.id(), "stale"));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM studio_draft_revision WHERE draft_id = ?", Integer.class, draftId));
    }
    @Test void repeatedRequestReturnsOriginalResultAndRejectsDifferentBody() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var first = idempotency.execute("operator", "createDraft", "request-1", new byte[]{1}, () -> {
            calls.incrementAndGet();
            return mapper.createObjectNode().put("id", "first");
        });
        var repeat = idempotency.execute("operator", "createDraft", "request-1", new byte[]{1}, () -> {
            calls.incrementAndGet();
            return mapper.createObjectNode().put("id", "second");
        });
        assertEquals(first, repeat);
        assertEquals(1, calls.get());
        assertThrows(StudioIdempotency.ConflictException.class, () -> idempotency.execute(
                "operator", "createDraft", "request-1", new byte[]{2}, () -> mapper.createObjectNode()));
    }

    @Test void jsonIdempotencyIgnoresObjectOrderButPreservesArrayOrder() throws Exception {
        var first=mapper.readTree("{\"items\":[{\"a\":1,\"b\":2},3]}");
        var same=mapper.readTree("{\"items\":[{\"b\":2,\"a\":1},3]}");
        var changed=mapper.readTree("{\"items\":[3,{\"a\":1,\"b\":2}]}");
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var result=idempotency.executeJson("operator","test-json","nested-key-001",first,()->{calls.incrementAndGet();return mapper.createObjectNode().put("ok",true);});
        assertEquals(result,idempotency.executeJson("operator","test-json","nested-key-001",same,()->{calls.incrementAndGet();return mapper.createObjectNode();}));
        assertEquals(1,calls.get());
        assertThrows(StudioIdempotency.ConflictException.class,()->idempotency.executeJson("operator","test-json","nested-key-001",changed,()->mapper.createObjectNode()));
    }

    @Test void generatedCaptionPreservesUnrelatedEditsAndRejectsChangedInputs() {
        UUID draftId=UUID.randomUUID();
        var initial=new DraftRevision(UUID.randomUUID(),"brief",mapper.createArrayNode(),"old",mapper.createObjectNode(),null);
        store.create(draftId,initial);
        var edited=store.edit(draftId,initial.id(),current->{var overlay=mapper.createObjectNode().put("title","New title");return new DraftRevision(UUID.randomUUID(),current.brief(),current.sources(),current.caption(),overlay,null);});
        var generated=store.completeCaption(draftId,initial.id(),"generated");
        assertEquals("generated",generated.caption());
        assertEquals("New title",generated.overlay().path("title").asText());
        assertNotEquals(edited.id(),generated.id());
        assertThrows(DraftRevision.StaleRevisionException.class,()->store.completeCaption(draftId,initial.id(),"older result"));
    }

}
