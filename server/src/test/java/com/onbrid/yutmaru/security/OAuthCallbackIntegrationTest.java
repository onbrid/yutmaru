package com.onbrid.yutmaru.security;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.onbrid.yutmaru.account.Account;
import com.onbrid.yutmaru.account.AccountLinkService;
import com.onbrid.yutmaru.YutmaruApplication;
import com.onbrid.yutmaru.session.IssuedSession;
import com.onbrid.yutmaru.session.SessionService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;

class OAuthCallbackIntegrationTest {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Test
    void csrfCleanupFailureRevokesIssuedAppSessionAndClearsItsCookie() throws Exception {
        AccountLinkService accounts = mock(AccountLinkService.class);
        SessionService sessions = mock(SessionService.class);
        org.springframework.mock.env.MockEnvironment environment = new org.springframework.mock.env.MockEnvironment();
        environment.setActiveProfiles("local");
        SessionCookie sessionCookie = new SessionCookie(environment);
        CookieCsrfTokenRepository csrfTokens = mock(CookieCsrfTokenRepository.class);
        IssuedSession issued = mock(IssuedSession.class);
        when(accounts.linkOrCreate(any())).thenReturn(new Account(42, "Test"));
        when(sessions.issue(42)).thenReturn(issued);
        when(issued.token()).thenReturn("mock-app-session-token");
        java.util.concurrent.atomic.AtomicInteger csrfSaveCalls = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            if (csrfSaveCalls.getAndIncrement() == 0) throw new IllegalStateException("mock cookie failure");
            return null;
        }).when(csrfTokens).saveToken(org.mockito.ArgumentMatchers.isNull(), any(), any());

        OAuthAuthenticationSuccessHandler handler = new OAuthAuthenticationSuccessHandler(accounts, sessions,
                sessionCookie, csrfTokens, "http://localhost:4200");
        var principal = new DefaultOAuth2User(java.util.List.of(new SimpleGrantedAuthority("ROLE_USER")),
                Map.of("id", "provider-subject"), "id");
        var authentication = mock(OAuth2AuthenticationToken.class);
        when(authentication.getAuthorizedClientRegistrationId()).thenReturn("kakao");
        when(authentication.getPrincipal()).thenReturn(principal);
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(new MockHttpServletRequest(), response, authentication);

        assertEquals(302, response.getStatus());
        assertEquals("http://localhost:4200/auth/callback?status=failed", response.getRedirectedUrl());
        String finalAppCookie = response.getHeaders("Set-Cookie").stream()
                .filter(value -> value.startsWith(SessionCookie.NAME + "="))
                .reduce((first, last) -> last).orElse("");
        assertTrue(finalAppCookie.contains("Max-Age=0"), response.getHeaders("Set-Cookie").toString());
        verify(sessions).revoke("mock-app-session-token");
    }

    @Test
    void kakaoOAuth2CallbackLinksByProviderSubjectIssuesAppSessionAndRefreshesCsrf() throws Exception {
        try (MockProvider provider = new MockProvider(); ConfigurableApplicationContext context = start(provider)) {
            String base = base(context);
            Authorization authorization = begin(base, "kakao");
            HttpResponse<String> callback = callback(base, "kakao", "kakao-code", authorization);

            assertEquals(302, callback.statusCode());
            assertEquals("http://localhost:4200/auth/callback?status=success", location(callback));
            String appCookie = cookie(callback, SessionCookie.NAME);
            assertNotNull(appCookie);
            String sessionAttrs = setCookie(callback, SessionCookie.NAME);
            assertTrue(sessionAttrs.contains("HttpOnly"));
            assertTrue(sessionAttrs.contains("Path=/api"));
            assertTrue(sessionAttrs.contains("SameSite=Lax"));
            assertFalse(sessionAttrs.contains("Secure"), "local profile uses HTTP");
            String clearedCsrf = lastSetCookie(callback, "XSRF-TOKEN");
            assertTrue(clearedCsrf.startsWith("XSRF-TOKEN=;"), "OAuth completion clears the pre-auth CSRF cookie");
            assertTrue(clearedCsrf.contains("Expires=Thu, 01 Jan 1970"), clearedCsrf);
            assertTrue(lastSetCookie(callback, "JSESSIONID").contains("Max-Age=0"),
                    "temporary state/nonce session is discarded");

            HttpResponse<String> session = get(base + "/api/auth/session", appCookie);
            assertEquals(200, session.statusCode(), session.body());
            assertTrue(session.body().contains("\"userId\":"));
            HttpResponse<String> nextCsrf = get(base + "/api/auth/csrf", appCookie);
            assertEquals(204, nextCsrf.statusCode());
            String refreshedCsrf = cookie(nextCsrf, "XSRF-TOKEN");
            assertNotNull(refreshedCsrf);
            assertNotEquals(authorization.csrfCookie, refreshedCsrf,
                    "the SPA fetches a fresh CSRF cookie after the pre-auth cookie was cleared");
            assertEquals(1, provider.kakaoUserInfoCalls.get());
        }
    }

    @Test
    void googleOidcCallbackValidatesNonceAndCreatesIndependentAppSession() throws Exception {
        try (MockProvider provider = new MockProvider(); ConfigurableApplicationContext context = start(provider)) {
            String base = base(context);
            Authorization authorization = begin(base, "google");
            provider.googleNonce.set(authorization.query.get("nonce"));
            HttpResponse<String> callback = callback(base, "google", "google-code", authorization);

            assertEquals(302, callback.statusCode(), callback.body());
            assertEquals("http://localhost:4200/auth/callback?status=success", location(callback));
            String appCookie = cookie(callback, SessionCookie.NAME);
            assertNotNull(appCookie);
            assertEquals(200, get(base + "/api/auth/session", appCookie).statusCode());
            assertEquals("provider-subject-7", provider.lastGoogleSubject.get());
        }
    }

    @Test
    void missingKakaoSubjectAndProviderTokenFailureReturnGenericFailureWithoutAppSession() throws Exception {
        try (MockProvider provider = new MockProvider(); ConfigurableApplicationContext context = start(provider)) {
            String base = base(context);
            provider.omitKakaoSubject.set(true);
            HttpResponse<String> missingSubject = callback(base, "kakao", "kakao-code", begin(base, "kakao"));
            assertGenericFailure(missingSubject);
            assertNull(cookie(missingSubject, SessionCookie.NAME));

            provider.failGoogleToken.set(true);
            Authorization google = begin(base, "google");
            provider.googleNonce.set(google.query.get("nonce"));
            HttpResponse<String> tokenFailure = callback(base, "google", "google-code", google);
            assertGenericFailure(tokenFailure);
            assertNull(cookie(tokenFailure, SessionCookie.NAME));
            assertFalse(tokenFailure.body().contains("invalid_grant"));
        }
    }

    @Test
    void googleNonceMismatchAndOAuthStateMismatchCannotCreateAppSession() throws Exception {
        try (MockProvider provider = new MockProvider(); ConfigurableApplicationContext context = start(provider)) {
            String base = base(context);
            Authorization google = begin(base, "google");
            provider.googleNonce.set("wrong-nonce");
            HttpResponse<String> nonceFailure = callback(base, "google", "google-code", google);
            assertGenericFailure(nonceFailure);
            assertNull(cookie(nonceFailure, SessionCookie.NAME));

            Authorization kakao = begin(base, "kakao");
            HttpResponse<String> stateFailure = get(base + "/login/oauth2/code/kakao?code=kakao-code&state=wrong-state",
                    kakao.sessionCookie);
            assertGenericFailure(stateFailure);
            assertNull(cookie(stateFailure, SessionCookie.NAME));
        }
    }

    private static void assertGenericFailure(HttpResponse<String> response) {
        assertEquals(302, response.statusCode(), response.body() + " headers=" + response.headers().map());
        assertEquals("http://localhost:4200/auth/callback?status=failed", location(response));
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(response.headers().firstValue("Referrer-Policy").orElse("").contains("no-referrer"));
    }

    private static Authorization begin(String base, String provider) throws Exception {
        HttpResponse<String> response = get(base + "/oauth2/authorization/" + provider, null);
        assertEquals(302, response.statusCode());
        return new Authorization(cookie(response, "JSESSIONID"), cookie(response, "XSRF-TOKEN"),
                query(URI.create(location(response))));
    }

    private static HttpResponse<String> callback(String base, String provider, String code, Authorization authorization)
            throws Exception {
        return get(base + "/login/oauth2/code/" + provider + "?code=" + code + "&state="
                + authorization.query.get("state"), authorization.sessionCookie);
    }

    private static ConfigurableApplicationContext start(MockProvider provider) {
        String base = provider.base();
        return new SpringApplicationBuilder(YutmaruApplication.class)
                .profiles("local", "oauth")
                .run("--server.port=0", "--logging.level.root=ERROR",
                        "--KAKAO_CLIENT_ID=test-kakao-client", "--KAKAO_CLIENT_SECRET=test-kakao-secret",
                        "--GOOGLE_CLIENT_ID=test-google-client", "--GOOGLE_CLIENT_SECRET=test-google-secret",
                        "--OAUTH_CALLBACK_BASE_URL=http://client.test:8080",
                        "--spring.security.oauth2.client.provider.kakao.authorization-uri=" + base + "/kakao/authorize",
                        "--spring.security.oauth2.client.provider.kakao.token-uri=" + base + "/kakao/token",
                        "--spring.security.oauth2.client.provider.kakao.user-info-uri=" + base + "/kakao/userinfo",
                        "--spring.security.oauth2.client.provider.kakao.user-name-attribute=id",
                        "--spring.security.oauth2.client.provider.google.issuer-uri=" + base,
                        "--spring.security.oauth2.client.provider.google.authorization-uri=" + base + "/google/authorize",
                        "--spring.security.oauth2.client.provider.google.token-uri=" + base + "/google/token",
                        "--spring.security.oauth2.client.provider.google.user-info-uri=" + base + "/google/userinfo",
                        "--spring.security.oauth2.client.provider.google.jwk-set-uri=" + base + "/google/jwks");
    }

    private static final class MockProvider implements AutoCloseable {
        final AtomicReference<String> googleNonce = new AtomicReference<>("unused");
        final AtomicReference<String> lastGoogleSubject = new AtomicReference<>();
        final AtomicBoolean omitKakaoSubject = new AtomicBoolean();
        final AtomicBoolean failGoogleToken = new AtomicBoolean();
        final AtomicInteger kakaoUserInfoCalls = new AtomicInteger();
        final KeyPair signingKey;
        final HttpServer server;

        MockProvider() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            signingKey = generator.generateKeyPair();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/.well-known/openid-configuration", exchange -> send(exchange, 200,
                    "application/json", "{\"issuer\":\"" + base() + "\",\"authorization_endpoint\":\""
                            + base() + "/google/authorize\",\"token_endpoint\":\"" + base()
                            + "/google/token\",\"userinfo_endpoint\":\"" + base()
                            + "/google/userinfo\",\"jwks_uri\":\"" + base()
                            + "/google/jwks\",\"response_types_supported\":[\"code\"],"
                            + "\"subject_types_supported\":[\"public\"],"
                            + "\"id_token_signing_alg_values_supported\":[\"RS256\"]}"));
            server.createContext("/kakao/authorize", exchange -> send(exchange, 501, "text/plain", ""));
            server.createContext("/google/authorize", exchange -> send(exchange, 501, "text/plain", ""));
            server.createContext("/kakao/token", exchange -> send(exchange, 200, "application/json",
                    "{\"access_token\":\"mock-kakao-access\",\"token_type\":\"Bearer\",\"expires_in\":3600}") );
            server.createContext("/kakao/userinfo", exchange -> {
                kakaoUserInfoCalls.incrementAndGet();
                send(exchange, 200, "application/json", omitKakaoSubject.get()
                        ? "{\"email\":\"must-not-be-identity@example.test\"}"
                        : "{\"id\":123456789,\"kakao_account\":{\"email\":\"must-not-be-identity@example.test\"}}");
            });
            server.createContext("/google/token", exchange -> {
                if (failGoogleToken.get()) {
                    send(exchange, 400, "application/json", "{\"error\":\"invalid_grant\"}");
                } else {
                    try {
                        String token = idToken(googleNonce.get());
                        send(exchange, 200, "application/json", "{\"access_token\":\"mock-google-access\","
                                + "\"token_type\":\"Bearer\",\"expires_in\":3600,\"scope\":\"openid profile email\","
                                + "\"id_token\":\"" + token + "\"}");
                    } catch (Exception failure) {
                        send(exchange, 500, "application/json", "{}");
                    }
                }
            });
            server.createContext("/google/userinfo", exchange -> {
                lastGoogleSubject.set("provider-subject-7");
                send(exchange, 200, "application/json", "{\"sub\":\"provider-subject-7\","
                        + "\"email\":\"must-not-be-identity@example.test\"}");
            });
            server.createContext("/google/jwks", exchange -> send(exchange, 200, "application/json", jwks()));
            server.start();
        }

        String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        private String idToken(String nonce) throws Exception {
            long now = Instant.now().getEpochSecond();
            String header = base64("{\"alg\":\"RS256\",\"kid\":\"mock-key\",\"typ\":\"JWT\"}");
            String claims = "{\"iss\":\"" + base() + "\",\"sub\":\"provider-subject-7\","
                    + "\"aud\":\"test-google-client\",\"iat\":" + now + ",\"exp\":" + (now + 300)
                    + ",\"nonce\":\"" + nonce + "\"}";
            String unsigned = header + "." + base64(claims);
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(signingKey.getPrivate());
            signer.update(unsigned.getBytes(StandardCharsets.US_ASCII));
            return unsigned + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign());
        }

        private String jwks() {
            var key = (java.security.interfaces.RSAPublicKey) signingKey.getPublic();
            return "{\"keys\":[{\"kty\":\"RSA\",\"use\":\"sig\",\"alg\":\"RS256\","
                    + "\"kid\":\"mock-key\",\"n\":\"" + unsignedBase64(key.getModulus())
                    + "\",\"e\":\"" + unsignedBase64(key.getPublicExponent()) + "\"}]}";
        }

        @Override public void close() { server.stop(0); }

        private static String unsignedBase64(BigInteger value) {
            byte[] bytes = value.toByteArray();
            if (bytes[0] == 0) bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }

        private static String base64(String value) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }
    }

    private record Authorization(String sessionCookie, String csrfCookie, Map<String, String> query) { }

    private static void send(HttpExchange exchange, int status, String type, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static HttpResponse<String> get(String url, String cookie) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET();
        if (cookie != null) request.header("Cookie", cookie);
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String base(ConfigurableApplicationContext context) {
        return "http://localhost:" + ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    private static String location(HttpResponse<?> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static String cookie(HttpResponse<?> response, String name) {
        return response.headers().allValues("Set-Cookie").stream().map(value -> value.split(";", 2)[0])
                .filter(value -> value.startsWith(name + "=")).findFirst().orElse(null);
    }

    private static String setCookie(HttpResponse<?> response, String name) {
        return response.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith(name + "="))
                .findFirst().orElse("");
    }

    private static String lastSetCookie(HttpResponse<?> response, String name) {
        return response.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith(name + "="))
                .reduce((first, last) -> last).orElse("");
    }

    private static Map<String, String> query(URI uri) {
        return Arrays.stream(uri.getRawQuery().split("&")).map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(pair -> decode(pair[0]), pair -> pair.length == 1 ? "" : decode(pair[1])));
    }

    private static String decode(String value) { return URLDecoder.decode(value, StandardCharsets.UTF_8); }
}
