package com.globalcodelabs.socialmediaplanner.studio;

import com.globalcodelabs.socialmediaplanner.domain.model.ApplicationSetting;
import com.globalcodelabs.socialmediaplanner.domain.repository.ApplicationSettingRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest(properties = {"spring.config.location=optional:classpath:/test-isolated.properties", "spring.jpa.hibernate.ddl-auto=validate", "spring.flyway.baseline-on-migrate=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = StudioReservationStoreTest.Config.class)
@Testcontainers
class StudioReservationStoreTest {
    @Container static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void database(DynamicPropertyRegistry p) {p.add("spring.datasource.url",db::getJdbcUrl);p.add("spring.datasource.username",db::getUsername);p.add("spring.datasource.password",db::getPassword);}
    @Configuration(proxyBeanMethods=false) @EnableAutoConfiguration @EntityScan(basePackageClasses=ApplicationSetting.class) @EnableJpaRepositories(basePackageClasses=ApplicationSettingRepository.class)
    @Import(StudioReservationStore.class) static class Config { }
    @Autowired StudioReservationStore reservations;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void concurrentReservationsCannotOverspendOrConsumeQuoteTwice() throws Exception {
        var brand=UUID.randomUUID().toString(); var draft=UUID.randomUUID(); var revision=UUID.randomUUID(); var first=UUID.randomUUID(); var second=UUID.randomUUID();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES (?,100)",brand);
            jdbc.update("INSERT INTO studio_draft(id,current_revision_id) VALUES (?,?)",draft,revision);
            jdbc.update("INSERT INTO studio_draft_revision(id,draft_id,brief,sources,caption,overlay) VALUES (?,?,'brief','[]','', '{}')",revision,draft);
            for(var id:new UUID[]{first,second}) jdbc.update("INSERT INTO studio_quote(id,draft_id,revision_id,brand_key,step,input,provider,model,amount_micros,price_version,expires_at) VALUES (?,?,?,?,'CAPTION','{}','mock','mock',80,'test',now()+interval '1 hour')",id,draft,revision,brand);
        });
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            Callable<String> a=() -> {start.await(); try {reservations.reserve(draft,first); return "OK";} catch(StudioReservationStore.ReservationException e) {return e.code();}};
            Callable<String> b=() -> {start.await(); try {reservations.reserve(draft,second); return "OK";} catch(StudioReservationStore.ReservationException e) {return e.code();}};
            var f1=pool.submit(a); var f2=pool.submit(b); start.countDown();
            var results=java.util.List.of(f1.get(10,TimeUnit.SECONDS),f2.get(10,TimeUnit.SECONDS));
            assertTrue(results.contains("OK")); assertTrue(results.contains("BUDGET_EXCEEDED"));
        }
        assertEquals(80L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key=?",Long.class,brand));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM studio_job WHERE draft_id=?",Integer.class,draft));
        UUID used=jdbc.queryForObject("SELECT quote_id FROM studio_job WHERE draft_id=?",UUID.class,draft);
        assertEquals("QUOTE_USED",assertThrows(StudioReservationStore.ReservationException.class,()->reservations.reserve(draft,used)).code());
        jdbc.update("UPDATE studio_budget SET spent_micros=120 WHERE brand_key=?",brand);
        UUID unused=used.equals(first)?second:first;
        assertEquals("BUDGET_EXCEEDED",assertThrows(StudioReservationStore.ReservationException.class,()->reservations.reserve(draft,unused)).code());
        assertNull(jdbc.queryForObject("SELECT consumed_at FROM studio_quote WHERE id=?",java.sql.Timestamp.class,unused));
    }
    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void expiredAndStaleQuotesDoNotReserveOrCreateJobs() {
        var brand=UUID.randomUUID().toString(); var draft=UUID.randomUUID(); var old=UUID.randomUUID(); var current=UUID.randomUUID(); var expired=UUID.randomUUID(); var stale=UUID.randomUUID();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES (?,100)",brand);
            jdbc.update("INSERT INTO studio_draft(id,current_revision_id) VALUES (?,?)",draft,current);
            for(var id:new UUID[]{old,current}) jdbc.update("INSERT INTO studio_draft_revision(id,draft_id,brief,sources,caption,overlay) VALUES (?,?,'brief','[]','', '{}')",id,draft);
            jdbc.update("INSERT INTO studio_quote(id,draft_id,revision_id,brand_key,step,input,provider,model,amount_micros,price_version,expires_at) VALUES (?,?,?,?,'CAPTION','{}','mock','mock',10,'test',now()-interval '1 hour')",expired,draft,current,brand);
            jdbc.update("INSERT INTO studio_quote(id,draft_id,revision_id,brand_key,step,input,provider,model,amount_micros,price_version,expires_at) VALUES (?,?,?,?,'CAPTION','{}','mock','mock',10,'test',now()+interval '1 hour')",stale,draft,old,brand);
        });
        assertEquals("QUOTE_EXPIRED",assertThrows(StudioReservationStore.ReservationException.class,()->reservations.reserve(draft,expired)).code());
        assertEquals("STALE_REVISION",assertThrows(StudioReservationStore.ReservationException.class,()->reservations.reserve(draft,stale)).code());
        assertEquals(0L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key=?",Long.class,brand));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM studio_job WHERE draft_id=?",Integer.class,draft));
    }

    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void jobInsertFailureRollsBackQuoteConsumptionAndReservation() {
        var brand=UUID.randomUUID().toString(); var draft=UUID.randomUUID(); var revision=UUID.randomUUID(); var quote=UUID.randomUUID();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES (?,100)",brand);
            jdbc.update("INSERT INTO studio_draft(id,current_revision_id) VALUES (?,?)",draft,revision);
            jdbc.update("INSERT INTO studio_draft_revision(id,draft_id,brief,sources,caption,overlay) VALUES (?,?,'brief','[]','', '{}')",revision,draft);
            jdbc.update("INSERT INTO studio_quote(id,draft_id,revision_id,brand_key,step,input,provider,model,amount_micros,price_version,expires_at) VALUES (?,?,?,?,'CAPTION','{}','mock','mock',10,'test',now()+interval '1 hour')",quote,draft,revision,brand);
            jdbc.update("INSERT INTO studio_job(id,draft_id,quote_id,state,reserved_micros) VALUES (?,?,?,'QUEUED',0)",UUID.randomUUID(),draft,quote);
        });
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->reservations.reserve(draft,quote));
        assertEquals(0L,jdbc.queryForObject("SELECT reserved_micros FROM studio_budget WHERE brand_key=?",Long.class,brand));
        assertNull(jdbc.queryForObject("SELECT consumed_at FROM studio_quote WHERE id=?",java.sql.Timestamp.class,quote));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM studio_job WHERE draft_id=?",Integer.class,draft));
    }

}
