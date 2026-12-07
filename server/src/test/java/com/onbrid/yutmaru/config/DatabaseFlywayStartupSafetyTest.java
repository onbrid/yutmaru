package com.onbrid.yutmaru.config;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DatabaseFlywayStartupSafetyTest {
    @Test
    void dbProfileDisablesFlywayByDefault() throws IOException {
        Properties dbProfile = PropertiesLoaderUtils.loadProperties(
                new ClassPathResource("application-db.properties"));

        assertEquals("false", dbProfile.getProperty("spring.flyway.enabled"),
                "The db profile must require an explicit migration runner");
    }
}
