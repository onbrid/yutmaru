package com.onbrid.yutmaru.security;

import com.onbrid.yutmaru.session.SessionService;
import com.onbrid.yutmaru.account.AccountLinkService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfiguration {
    @Bean
    SecurityFilterChain applicationSecurity(HttpSecurity http, SessionService sessions, SessionCookie cookie,
            AccountLinkService accounts,
            Environment environment) throws Exception {
        CookieCsrfTokenRepository csrfRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        // The root Angular application reads this cookie through document.cookie.
        // Keep the HttpOnly session cookie scoped to /api, but expose the XSRF cookie
        // to the SPA so Angular can send its value in X-XSRF-TOKEN.
        csrfRepository.setCookiePath("/");
        csrfRepository.setCookieCustomizer(builder -> builder.sameSite("Lax").secure(cookie.isSecure()));

        http.csrf(csrf -> csrf.csrfTokenRepository(csrfRepository)
                        .csrfTokenRequestHandler(new SpaCsrfTokenRequestHandler())
                        .ignoringRequestMatchers("/api/games/**"))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/api/games/**", "/api/auth/csrf", "/api/auth/logout").permitAll()
                        .requestMatchers("/api/auth/session").authenticated()
                        .anyRequest().permitAll())
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, exception) ->
                        writeUnauthorized(response)))
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .addFilterBefore(new SessionAuthenticationFilter(sessions), UsernamePasswordAuthenticationFilter.class);
        if (environment.matchesProfiles("oauth")) {
            String frontendBaseUrl = environment.getProperty("yutmaru.auth.frontend-base-url", "http://localhost:4200");
            DefaultOAuth2UserService providerUserService = new DefaultOAuth2UserService();
            http.oauth2Login(oauth -> oauth
                    .userInfoEndpoint(userInfo -> userInfo.userService(userRequest -> {
                        try {
                            return providerUserService.loadUser(userRequest);
                        } catch (IllegalArgumentException invalidProviderUserInfo) {
                            // A missing Kakao id must follow the same generic callback failure
                            // path as rejected tokens, without exposing provider response details.
                            throw new OAuth2AuthenticationException(new OAuth2Error("invalid_user_info"));
                        }
                    }))
                    .successHandler(new OAuthAuthenticationSuccessHandler(accounts, sessions, cookie,
                            csrfRepository, frontendBaseUrl))
                    .failureHandler(new OAuthAuthenticationFailureHandler(csrfRepository,
                            frontendBaseUrl + "/auth/callback", cookie)));
        }
        return http.build();
    }

    private static void writeUnauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":\"Unauthorized\"}");
    }

    /** Uses XOR masking for rendered tokens while accepting Angular's plain cookie/header value. */
    private static final class SpaCsrfTokenRequestHandler implements CsrfTokenRequestHandler {
        private final CsrfTokenRequestHandler plain = new CsrfTokenRequestAttributeHandler();
        private final XorCsrfTokenRequestAttributeHandler xor = new XorCsrfTokenRequestAttributeHandler();

        private SpaCsrfTokenRequestHandler() { xor.setCsrfRequestAttributeName(null); }

        @Override
        public void handle(jakarta.servlet.http.HttpServletRequest request,
                HttpServletResponse response, java.util.function.Supplier<CsrfToken> csrfToken) {
            xor.handle(request, response, csrfToken);
            csrfToken.get(); // Force deferred token creation so the SPA cookie is materialized.
        }

        @Override
        public String resolveCsrfTokenValue(jakarta.servlet.http.HttpServletRequest request, CsrfToken csrfToken) {
            String header = request.getHeader(csrfToken.getHeaderName());
            return StringUtils.hasText(header) ? plain.resolveCsrfTokenValue(request, csrfToken)
                    : xor.resolveCsrfTokenValue(request, csrfToken);
        }
    }
}
