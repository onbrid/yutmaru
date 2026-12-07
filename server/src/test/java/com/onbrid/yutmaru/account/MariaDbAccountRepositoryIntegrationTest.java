package com.onbrid.yutmaru.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class MariaDbAccountRepositoryIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";

    @Container
    private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_account_test")
            .withUsername("yutmaru_test")
            .withPassword("yutmaru_test")
            .withUrlParam("sslMode", "disable");

    private static JdbcTemplate jdbc;
    private static AccountLinkService service;

    @BeforeAll
    static void migrateAndCreateService() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        DataSource dataSource = new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        service = new AccountLinkService(new MariaDbAccountRepository(jdbc,
                new DataSourceTransactionManager(dataSource)));
    }

    @BeforeEach
    void clearAccountRows() {
        jdbc.update("DELETE FROM login_identity");
        jdbc.update("DELETE FROM app_user");
    }

    @Test
    void createsAndRetriesAgainstV1WithoutReplacingNickname() {
        VerifiedIdentity identity = new VerifiedIdentity(VerifiedIdentity.Provider.KAKAO, "opaque/Case-01");

        Account first = service.linkOrCreate(identity);
        jdbc.update("UPDATE app_user SET nickname = ? WHERE id = ?", "사용자 변경 닉네임", first.userId());
        Account retry = service.linkOrCreate(identity);

        assertEquals(first.userId(), retry.userId());
        assertEquals("사용자 변경 닉네임", retry.nickname());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM login_identity", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM login_identity WHERE password_hash IS NOT NULL", Integer.class));
    }

    @Test
    void newOAuthIdentityIsNotLinkedToExistingLocalGameOwner() {
        KeyHolder ownerKey = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(
                    "INSERT INTO app_user (nickname) VALUES (?)", Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, "Yutmaru local game owner");
            return statement;
        }, ownerKey);
        Number generatedOwnerId = ownerKey.getKey();
        assertNotNull(generatedOwnerId, "the local owner user ID should be generated");
        long ownerUserId = generatedOwnerId.longValue();

        VerifiedIdentity identity = new VerifiedIdentity(VerifiedIdentity.Provider.KAKAO, "local-owner-separation");
        Account linkedAccount = service.linkOrCreate(identity);

        assertNotEquals(ownerUserId, linkedAccount.userId(), "OAuth identity must receive its own account");
        assertEquals(linkedAccount.userId(), jdbc.queryForObject(
                "SELECT user_id FROM login_identity WHERE provider = ? AND subject_key = ?",
                Long.class, identity.provider().name(), identity.subjectBytes()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM login_identity WHERE user_id = ?", Integer.class, ownerUserId));
    }

    @Test
    void concurrentFirstLinksConvergeOnOneUserAndIdentity() throws Exception {
        VerifiedIdentity identity = new VerifiedIdentity(VerifiedIdentity.Provider.GOOGLE, "parallel-user-東京");
        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Account>> results = new ArrayList<>();
        try {
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("start latch timed out");
                    return service.linkOrCreate(identity);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS), "all account calls should be ready");
            start.countDown();
            List<Account> accounts = new ArrayList<>();
            for (Future<Account> result : results) accounts.add(result.get(15, TimeUnit.SECONDS));

            long winningUserId = accounts.get(0).userId();
            assertTrue(accounts.stream().allMatch(account -> account.userId() == winningUserId));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Integer.class));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM login_identity", Integer.class));
            assertNotEquals("Yutmaru local game owner", accounts.get(0).nickname());
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "account workers should terminate");
        }
    }
}
