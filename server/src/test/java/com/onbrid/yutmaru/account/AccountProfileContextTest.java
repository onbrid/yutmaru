package com.onbrid.yutmaru.account;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

class AccountProfileContextTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AccountBeans.class, DatabaseAdapterDependencies.class);

    @Test
    void localProfileHasOneServiceAndInMemoryAdapter() {
        runner.withPropertyValues("spring.profiles.active=local").run(context -> {
            assertNull(context.getStartupFailure());
            assertNotNull(context.getBean(AccountLinkService.class));
            assertInstanceOf(InMemoryAccountRepository.class, context.getBean(AccountRepository.class));
        });
    }

    @Test
    void dbProfileHasOneServiceAndMariaDbAdapter() {
        runner.withPropertyValues("spring.profiles.active=db").run(context -> {
            assertNull(context.getStartupFailure());
            assertNotNull(context.getBean(AccountLinkService.class));
            assertInstanceOf(MariaDbAccountRepository.class, context.getBean(AccountRepository.class));
        });
    }

    @Configuration(proxyBeanMethods = false)
    @Import({AccountLinkService.class, InMemoryAccountRepository.class, MariaDbAccountRepository.class})
    static class AccountBeans { }

    @Configuration(proxyBeanMethods = false)
    static class DatabaseAdapterDependencies {
        @Bean
        JdbcTemplate jdbcTemplate() {
            return mock(JdbcTemplate.class);
        }

        @Bean
        PlatformTransactionManager transactionManager() {
            return mock(PlatformTransactionManager.class);
        }
    }
}
