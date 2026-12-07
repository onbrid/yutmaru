package com.onbrid.yutmaru.config;

import com.onbrid.yutmaru.YutmaruApplication;
import com.onbrid.yutmaru.storage.MariaDbGameRepository;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class DatabaseProfileConfigTest {
    @Test
    void defaultsToLocalProfileWithPersistenceDisabled() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(YutmaruApplication.class)
                .run("--spring.main.web-application-type=none", "--logging.level.root=ERROR")) {
            assertEquals("local", context.getEnvironment().getProperty("spring.profiles.default"));
            assertFalse(context.getEnvironment().getProperty("yutmaru.persistence.enabled", Boolean.class, true));
            assertEquals(null, context.getEnvironment().getProperty("spring.datasource.url"));
            assertEquals(null, context.getEnvironment().getProperty("spring.datasource.hikari.data-source-properties.sslMode"));
            assertNotNull(context.getBean(com.onbrid.yutmaru.api.GameService.class));
            assertTrue(context.getBeansOfType(javax.sql.DataSource.class).isEmpty());
            assertTrue(context.getBeansOfType(org.flywaydb.core.Flyway.class).isEmpty());
            assertTrue(context.getBeansOfType(org.apache.ibatis.session.SqlSessionFactory.class).isEmpty());
        }
    }

    @Test
    void dbProfileMapsRequiredEnvironmentPropertiesWithoutConnecting() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(YutmaruApplication.class)
                .profiles("db")
                .properties(
                        "spring.main.web-application-type=none",
                        "logging.level.root=ERROR",
                        "spring.autoconfigure.exclude=org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,org.mybatis.spring.boot.autoconfigure.MybatisAutoConfiguration",
                        "YUTMARU_DB_URL=jdbc:mariadb://example.invalid:3306/yutmaru",
                        "YUTMARU_DB_USERNAME=example-user",
                        "YUTMARU_DB_PASSWORD=example-password")
                .run()) {
            assertTrue(context.getEnvironment().getProperty("yutmaru.persistence.enabled", Boolean.class));
            assertEquals("jdbc:mariadb://example.invalid:3306/yutmaru",
                    context.getEnvironment().getProperty("spring.datasource.url"));
            assertEquals("example-user", context.getEnvironment().getProperty("spring.datasource.username"));
            assertEquals("example-password", context.getEnvironment().getProperty("spring.datasource.password"));
            HikariDataSource dataSource = context.getBean(HikariDataSource.class);
            assertEquals("disable", dataSource.getDataSourceProperties().getProperty("sslMode"));
            assertEquals(5, dataSource.getMaximumPoolSize());
            assertFalse(context.getEnvironment().getProperty("spring.flyway.enabled", Boolean.class));
            assertTrue(context.getBean(MariaDbGameRepository.class) != null);
        }
    }

    @Test
    void eachRequiredDbEnvironmentVariableRejectsMissingAndBlankValuesBeforeContextStarts() {
        Map<String, String> valid = Map.of(
                "YUTMARU_DB_URL", "jdbc:mariadb://example.invalid:3306/yutmaru",
                "YUTMARU_DB_USERNAME", "example-user",
                "YUTMARU_DB_PASSWORD", "example-password");

        for (String missingVariable : valid.keySet()) {
            assertDbStartupRejected(valid, missingVariable, null);
            assertDbStartupRejected(valid, missingVariable, "");
        }
    }

    private void assertDbStartupRejected(Map<String, String> valid, String invalidVariable, String value) {
        Properties properties = new Properties();
        properties.setProperty("spring.main.web-application-type", "none");
        properties.setProperty("logging.level.root", "ERROR");
        valid.forEach((name, validValue) -> {
            if (!name.equals(invalidVariable)) {
                properties.setProperty(name, validValue);
            }
        });
        if (value != null) {
            properties.setProperty(invalidVariable, value);
        }

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> new SpringApplicationBuilder(YutmaruApplication.class).profiles("db").properties(properties).run());
        String messages = causeMessages(error);
        assertTrue(messages.contains(invalidVariable), messages);
        assertTrue(messages.contains("requires non-blank"), messages);
    }

    private String causeMessages(Throwable error) {
        StringBuilder messages = new StringBuilder();
        for (Throwable current = error; current != null; current = current.getCause()) {
            messages.append(current.getMessage()).append('\n');
        }
        return messages.toString();
    }
}
