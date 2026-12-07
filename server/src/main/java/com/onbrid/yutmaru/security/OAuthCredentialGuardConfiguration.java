package com.onbrid.yutmaru.security;

import java.util.List;
import java.util.stream.Collectors;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@Profile("oauth")
class OAuthCredentialGuardConfiguration {
    private static final List<String> REQUIRED = List.of(
            "KAKAO_CLIENT_ID", "KAKAO_CLIENT_SECRET", "GOOGLE_CLIENT_ID", "GOOGLE_CLIENT_SECRET");

    @Bean
    static BeanFactoryPostProcessor requireOAuthCredentials(Environment environment) {
        return beanFactory -> {
            List<String> missing = REQUIRED.stream()
                    .filter(name -> !StringUtils.hasText(environment.getProperty(name)))
                    .toList();
            if (!missing.isEmpty()) {
                throw new IllegalStateException("OAuth profile requires credentials for: "
                        + missing.stream().collect(Collectors.joining(", ")));
            }
        };
    }
}
