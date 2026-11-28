package com.globalcodelabs.socialmediaplanner.studio;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.DriverManager;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class StudioLegacyMigrationTest {
    @Container static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test void migratesExistingContentAndSettingsWithoutChangingThem() throws Exception {
        Flyway.configure().dataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword())
                .locations("classpath:db/migration").target("13").load().migrate();
        UUID id = UUID.randomUUID();
        try (var connection = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword())) {
            try (var statement = connection.prepareStatement("INSERT INTO content(id,platform,content_type,status,text,title) VALUES (?,'INSTAGRAM','POST','DRAFT','Legacy caption','Legacy title')")) {
                statement.setObject(1, id);
                statement.executeUpdate();
            }
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO application_setting(setting_key,setting_value) VALUES ('legacy-test','old value')");
            }
        }
        var result = Flyway.configure().dataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword())
                .locations("classpath:db/migration").load().migrate();
        assertEquals(12, result.migrationsExecuted);
        try (var connection = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword())) {
            try (var statement = connection.prepareStatement("SELECT text,title,status FROM content WHERE id=?")) {
                statement.setObject(1, id);
                try (var rows = statement.executeQuery()) {
                    assertTrue(rows.next()); assertEquals("Legacy caption", rows.getString(1));
                    assertEquals("Legacy title", rows.getString(2)); assertEquals("DRAFT", rows.getString(3));
                }
            }
            try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT setting_value FROM application_setting WHERE setting_key='legacy-test'")) {
                assertTrue(rows.next()); assertEquals("old value", rows.getString(1));
            }
        }
    }
}
