package com.onbrid.yutmaru.session;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

class SessionProfileContextTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SessionBeans.class, DatabaseDependencies.class);

    @Test
    void localProfileSelectsInMemoryRepositoryAndService() {
        runner.withPropertyValues("spring.profiles.active=local").run(context -> {
            assertNull(context.getStartupFailure());
            assertNotNull(context.getBean(SessionService.class));
            assertInstanceOf(InMemorySessionRepository.class, context.getBean(SessionRepository.class));
        });
    }

    @Test
    void dbProfileSelectsMariaDbRepositoryAndService() {
        runner.withPropertyValues("spring.profiles.active=db").run(context -> {
            assertNull(context.getStartupFailure());
            assertNotNull(context.getBean(SessionService.class));
            assertInstanceOf(MariaDbSessionRepository.class, context.getBean(SessionRepository.class));
        });
    }

    @Configuration(proxyBeanMethods = false)
    @Import({SessionService.class, SessionConfiguration.class,
            InMemorySessionRepository.class, MariaDbSessionRepository.class})
    static class SessionBeans { }

    @Configuration(proxyBeanMethods = false)
    static class DatabaseDependencies {
        @Bean JdbcTemplate jdbcTemplate() { return mock(JdbcTemplate.class); }
    }
}
