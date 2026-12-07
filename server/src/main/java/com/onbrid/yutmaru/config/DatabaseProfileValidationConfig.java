package com.onbrid.yutmaru.config;

import java.util.List;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Profile("db")
class DatabaseProfileValidationConfig {
    private static final List<String> REQUIRED_VARIABLES = List.of(
            "YUTMARU_DB_URL", "YUTMARU_DB_USERNAME", "YUTMARU_DB_PASSWORD");

    @Bean
    static BeanFactoryPostProcessor validateRequiredDatabaseEnvironment(Environment environment) {
        List<String> missing = REQUIRED_VARIABLES.stream()
                .filter(name -> environment.getProperty(name) == null || environment.getProperty(name).isBlank())
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("Active 'db' profile requires non-blank environment variable(s): "
                    + String.join(", ", missing));
        }
        return beanFactory -> { };
    }
}
