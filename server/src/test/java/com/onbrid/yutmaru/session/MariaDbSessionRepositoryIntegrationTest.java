package com.onbrid.yutmaru.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class MariaDbSessionRepositoryIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    private static final Instant NOW = Instant.parse("2026-11-28T03:00:00Z");

    @Container
    private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_session_test")
            .withUsername("yutmaru_test")
            .withPassword("yutmaru_test")
            .withUrlParam("sslMode", "disable");

    private static JdbcTemplate jdbc;
    private static SessionService service;

    @BeforeAll
    static void migrateAndCreateService() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        service = new SessionService(new MariaDbSessionRepository(jdbc),
                new java.security.SecureRandom(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @BeforeEach
    void clearRows() {
        jdbc.update("DELETE FROM app_session");
        jdbc.update("DELETE FROM login_identity");
        jdbc.update("DELETE FROM app_user");
    }

    @Test
    void issuePersistsDigestAndAuthenticationSurvivesRepositoryRecreation() {
        long userId = createUser("session-issue");
        IssuedSession issued = service.issue(userId);

        assertEquals(Optional.of(issued.session()), service.authenticate(issued.token()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM app_session", Integer.class));
        byte[] storedDigest = jdbc.queryForObject(
                "SELECT token_digest FROM app_session", (row, index) -> row.getBytes(1));
        assertNotNull(storedDigest);
        assertEquals(32, storedDigest.length);
        assertFalse(java.util.Arrays.equals(issued.token().getBytes(java.nio.charset.StandardCharsets.UTF_8), storedDigest));

        SessionService recreated = new SessionService(new MariaDbSessionRepository(jdbc),
                new java.security.SecureRandom(), Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC));
        assertEquals(Optional.of(issued.session()), recreated.authenticate(issued.token()));
    }

    @Test
    void expirationAndRevocationArePersistedAndBoundaryIsExclusive() {
        long userId = createUser("session-expiry");
        IssuedSession issued = service.issue(userId);
        SessionService atExpiry = new SessionService(new MariaDbSessionRepository(jdbc),
                new java.security.SecureRandom(), Clock.fixed(issued.session().expiresAt(), ZoneOffset.UTC));
        assertTrue(atExpiry.authenticate(issued.token()).isEmpty());

        service.revoke(issued.token());
        service.revoke(issued.token());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM app_session WHERE revoked_at IS NOT NULL", Integer.class));
        assertTrue(service.authenticate(issued.token()).isEmpty());
    }

    @Test
    void v2ForeignKeyRejectsSessionForUnknownUser() {
        byte[] digest = new byte[32];
        java.util.Arrays.fill(digest, (byte) 0x5A);
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(connection -> {
            var statement = connection.prepareStatement(
                    "INSERT INTO app_session (token_digest, user_id, created_at, expires_at) VALUES (?, ?, ?, ?)");
            statement.setBytes(1, digest);
            statement.setLong(2, 9_999_999L);
            statement.setTimestamp(3, java.sql.Timestamp.from(NOW));
            statement.setTimestamp(4, java.sql.Timestamp.from(NOW.plusSeconds(60)));
            return statement;
        }));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM app_session", Integer.class));
    }

    private long createUser(String nickname) {
        jdbc.update("INSERT INTO app_user (nickname) VALUES (?)", nickname);
        return jdbc.queryForObject("SELECT id FROM app_user WHERE nickname = ?", Long.class, nickname);
    }
}
