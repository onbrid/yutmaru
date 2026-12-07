package com.onbrid.yutmaru.security;

import static org.junit.jupiter.api.Assertions.*;

import com.onbrid.yutmaru.YutmaruApplication;
import com.onbrid.yutmaru.session.SessionService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class AuthHttpSecurityTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void anonymousSessionIsJson401AndIssuedSessionCookieAuthenticates() throws Exception {
        try (ConfigurableApplicationContext context = start()) {
            assertTrue(context.getBeansOfType(ClientRegistrationRepository.class).isEmpty(),
                    "default local startup must not require or configure OAuth credentials");
            String base = base(context);
            HttpResponse<String> anonymous = send("GET", base + "/api/auth/session", null, null, null);
            assertEquals(401, anonymous.statusCode());
            assertTrue(anonymous.headers().firstValue("Content-Type").orElse("").contains("application/json"));
            assertEquals("Unauthorized", JSON.readTree(anonymous.body()).get("error").asText());

            String token = context.getBean(SessionService.class).issue(73).token();
            HttpResponse<String> authenticated = send("GET", base + "/api/auth/session", null,
                    SessionCookie.NAME + "=" + token, null);
            assertEquals(200, authenticated.statusCode(), authenticated.body());
            JsonNode body = JSON.readTree(authenticated.body());
            assertEquals(73, body.get("userId").asLong());
            assertTrue(body.has("expiresAt"));

            HttpResponse<String> invalid = send("GET", base + "/api/auth/session", null,
                    SessionCookie.NAME + "=invalid-token", null);
            assertEquals(401, invalid.statusCode());
        }
    }

    @Test
    void csrfCookieAndLogoutEnforceCsrfAndRevokeSession() throws Exception {
        try (ConfigurableApplicationContext context = start()) {
            String base = base(context);
            HttpResponse<String> csrf = send("GET", base + "/api/auth/csrf", null, null, null);
            assertEquals(204, csrf.statusCode());
            String csrfCookie = cookiePair(csrf, "XSRF-TOKEN");
            assertNotNull(csrfCookie);
            String csrfAttributes = csrf.headers().allValues("Set-Cookie").stream()
                    .filter(value -> value.startsWith("XSRF-TOKEN=")).findFirst().orElseThrow();
            assertTrue(csrfAttributes.matches("(?i).*;\\s*Path=/\\s*(;.*|$).*"), csrfAttributes);
            assertTrue(csrfAttributes.contains("SameSite=Lax"), csrfAttributes);
            assertFalse(csrfAttributes.contains("HttpOnly"), csrfAttributes);
            // A root-path SPA can read Path=/ through document.cookie; the opaque
            // session cookie remains HttpOnly and is cleared only at /api.

            String token = context.getBean(SessionService.class).issue(74).token();
            String cookies = SessionCookie.NAME + "=" + token + "; " + csrfCookie;
            HttpResponse<String> blocked = send("POST", base + "/api/auth/logout", "", cookies, null);
            assertEquals(403, blocked.statusCode());
            assertEquals(200, send("GET", base + "/api/auth/session", null,
                    SessionCookie.NAME + "=" + token, null).statusCode());

            HttpResponse<String> logout = send("POST", base + "/api/auth/logout", "", cookies,
                    csrfCookie.substring("XSRF-TOKEN=".length()));
            assertEquals(204, logout.statusCode());
            String clear = logout.headers().firstValue("Set-Cookie").orElse("");
            assertTrue(clear.contains("YUTMARU_SESSION="));
            assertTrue(clear.contains("Max-Age=0"));
            assertTrue(clear.contains("HttpOnly"));
            assertTrue(clear.contains("Path=/api"));
            assertTrue(clear.contains("SameSite=Lax"));
            assertEquals(401, send("GET", base + "/api/auth/session", null,
                    SessionCookie.NAME + "=" + token, null).statusCode());
        }
    }

    @Test
    void sessionCookieAttributesAndGamesRemainAnonymousWithoutCsrf() throws Exception {
        try (ConfigurableApplicationContext context = start()) {
            String base = base(context);
            HttpResponse<String> csrf = send("GET", base + "/api/auth/csrf", null, null, null);
            String csrfCookie = cookiePair(csrf, "XSRF-TOKEN");
            String token = context.getBean(SessionService.class).issue(75).token();
            HttpResponse<String> logout = send("POST", base + "/api/auth/logout", "",
                    SessionCookie.NAME + "=" + token + "; " + csrfCookie,
                    csrfCookie.substring("XSRF-TOKEN=".length()));
            assertEquals(204, logout.statusCode());
            String clear = logout.headers().firstValue("Set-Cookie").orElse("");
            assertTrue(clear.contains("HttpOnly"));
            assertTrue(clear.contains("Secure") == false, "local profile must allow plain HTTP");
            assertTrue(clear.contains("SameSite=Lax"));
            assertTrue(clear.contains("Path=/api"));
            assertTrue(clear.contains("Max-Age=0"));

            HttpResponse<String> game = send("POST", base + "/api/games",
                    "{\"teams\":[{\"name\":\"Blue\",\"participants\":[\"A\"]},{\"name\":\"Red\",\"participants\":[\"B\"]}],\"piecesPerTeam\":2,\"backDoEnabled\":false}", null, null);
            assertEquals(200, game.statusCode(), game.body());
        }
    }

    @Test
    void expiredSessionIsRejectedOverHttp() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        try (ConfigurableApplicationContext context = start(TestClockConfiguration.class, clock)) {
            String base = base(context);
            SessionService sessions = context.getBean(SessionService.class);
            String token = sessions.issue(76).token();
            clock.advance(Duration.ofDays(7));
            assertTrue(sessions.authenticate(token).isEmpty(),
                    "session service must reject a token at the exact expiry boundary");
            HttpResponse<String> expired = send("GET", base + "/api/auth/session", null,
                    SessionCookie.NAME + "=" + token, null);
            assertEquals(401, expired.statusCode());
            assertEquals("Unauthorized", JSON.readTree(expired.body()).get("error").asText());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfiguration {
        static Clock testClock;
        @Bean @Primary Clock testSessionClock() { return testClock; }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;
        MutableClock(Instant instant) { this.instant = instant; }
        synchronized void advance(Duration duration) { instant = instant.plus(duration); }
        @Override public synchronized Instant instant() { return instant; }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    private ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(YutmaruApplication.class)
                .properties("server.port=0", "logging.level.root=ERROR").run();
    }

    private ConfigurableApplicationContext start(Class<?> config, Clock clock) {
        TestClockConfiguration.testClock = clock;
        return new SpringApplicationBuilder(YutmaruApplication.class, config)
                .properties("server.port=0", "logging.level.root=ERROR").run();
    }

    private String base(ConfigurableApplicationContext context) {
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        return "http://localhost:" + port;
    }

    private String cookiePair(HttpResponse<?> response, String name) {
        return response.headers().allValues("Set-Cookie").stream()
                .map(value -> value.split(";", 2)[0]).filter(value -> value.startsWith(name + "="))
                .findFirst().orElse(null);
    }

    private HttpResponse<String> send(String method, String url, String body, String cookies, String csrfHeader)
            throws Exception {
        URI uri = URI.create(url);
        HttpRequest.Builder request = HttpRequest.newBuilder(uri);
        request.timeout(Duration.ofSeconds(15));
        if (method.equals("POST") && uri.getPath().equals("/api/games"))
            request.header("X-Yutmaru-Device-Id", "00000000-0000-0000-0000-000000000001");
        if (cookies != null) request.header("Cookie", cookies);
        if (csrfHeader != null) request.header("X-XSRF-TOKEN", csrfHeader);
        if (method.equals("GET")) request.GET();
        else request.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        try {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.net.http.HttpTimeoutException timeout) {
            throw new AssertionError("HTTP request timed out: " + method + " " + uri, timeout);
        }
    }
}
