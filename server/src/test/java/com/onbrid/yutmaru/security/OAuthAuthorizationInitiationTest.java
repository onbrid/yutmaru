package com.onbrid.yutmaru.security;

import static org.junit.jupiter.api.Assertions.*;

import com.onbrid.yutmaru.YutmaruApplication;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;

class OAuthAuthorizationInitiationTest {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    @Test
    void providersRedirectWithFrameworkStateAndGoogleOidcNonce() throws Exception {
        HttpServer authorizationServer = mockOAuthServer();
        try {
            authorizationServer.start();
            MockProviderUris mockUris = mockProviderUris(authorizationServer);
            try (ConfigurableApplicationContext context = start(mockUris)) {
                assertProviderUrisAreLocal(context, mockUris);
                String base = base(context);
                HttpResponse<String> kakao = get(base + "/oauth2/authorization/kakao", null);
                assertEquals(302, kakao.statusCode());
                URI kakaoRedirect = URI.create(kakao.headers().firstValue("Location").orElseThrow());
                Map<String, String> kakaoQuery = query(kakaoRedirect);
                assertEquals(mockUris.kakaoAuthorization(), kakaoRedirect.toString().split("\\?", 2)[0]);
                assertEquals("test-kakao-client", kakaoQuery.get("client_id"));
                assertEquals("http://client.test:8080/login/oauth2/code/kakao", kakaoQuery.get("redirect_uri"));
                assertNotNull(kakaoQuery.get("state"));
                assertFalse(kakaoQuery.get("state").isBlank());
                assertFalse(kakaoQuery.containsKey("nonce"), "Kakao is configured as OAuth2, not OIDC");

                HttpResponse<String> google = get(base + "/oauth2/authorization/google", null);
                assertEquals(302, google.statusCode());
                URI googleRedirect = URI.create(google.headers().firstValue("Location").orElseThrow());
                Map<String, String> googleQuery = query(googleRedirect);
                assertEquals(mockUris.googleAuthorization(), googleRedirect.toString().split("\\?", 2)[0]);
                assertEquals("test-google-client", googleQuery.get("client_id"));
                assertEquals("http://client.test:8080/login/oauth2/code/google", googleQuery.get("redirect_uri"));
                assertEquals("openid profile email", googleQuery.get("scope"));
                assertNotNull(googleQuery.get("state"));
                assertNotNull(googleQuery.get("nonce"));
                assertFalse(googleQuery.get("nonce").isBlank());
            }
        } finally {
            authorizationServer.stop(0);
        }
    }

    @Test
    void stateChangesAndAuthorizationResponseMustReturnToTheInitiatingSession() throws Exception {
        HttpServer authorizationServer = mockOAuthServer();
        try {
            authorizationServer.start();
            MockProviderUris mockUris = mockProviderUris(authorizationServer);
            try (ConfigurableApplicationContext context = start(mockUris)) {
                String base = base(context);
                HttpResponse<String> first = get(base + "/oauth2/authorization/google", null);
                String firstSession = cookie(first, "JSESSIONID");
                String firstState = query(URI.create(first.headers().firstValue("Location").orElseThrow())).get("state");
                assertNotNull(firstSession);

                HttpResponse<String> second = get(base + "/oauth2/authorization/google", firstSession);
                String secondState = query(URI.create(second.headers().firstValue("Location").orElseThrow())).get("state");
                assertNotEquals(firstState, secondState, "Spring must generate a fresh state for each authorization request");

                HttpResponse<String> independentBrowserStart = get(base + "/oauth2/authorization/google", null);
                String independentBrowserSession = cookie(independentBrowserStart, "JSESSIONID");
                assertNotNull(independentBrowserSession);
                String independentBrowserState = query(URI.create(
                        independentBrowserStart.headers().firstValue("Location").orElseThrow())).get("state");
                assertNotEquals(firstState, independentBrowserState);

                HttpResponse<String> otherBrowserCallback = get(
                        base + "/login/oauth2/code/google?code=mock-code&state=" + firstState, null);
                assertEquals(302, otherBrowserCallback.statusCode());
                assertEquals("http://localhost:4200/auth/callback?status=failed",
                        otherBrowserCallback.headers().firstValue("Location").orElseThrow());

                HttpResponse<String> crossSessionCallback = get(
                        base + "/login/oauth2/code/google?code=mock-code&state=" + firstState,
                        independentBrowserSession);
                assertEquals(302, crossSessionCallback.statusCode(),
                        "A state issued to one browser session must be rejected by another session");
                assertEquals("http://localhost:4200/auth/callback?status=failed",
                        crossSessionCallback.headers().firstValue("Location").orElseThrow());

                HttpResponse<String> wrongStateCallback = get(
                        base + "/login/oauth2/code/google?code=mock-code&state=wrong-state", firstSession);
                assertEquals(302, wrongStateCallback.statusCode());
                assertEquals("http://localhost:4200/auth/callback?status=failed",
                        wrongStateCallback.headers().firstValue("Location").orElseThrow());
            }
        } finally {
            authorizationServer.stop(0);
        }
    }

    @Test
    void oauthProfileFailsFastWhenARequiredSecretIsMissingWithoutExposingValues() {
        Exception failure = assertThrows(Exception.class, () -> new SpringApplicationBuilder(YutmaruApplication.class)
                .profiles("local", "oauth")
                .run("--server.port=0", "--logging.level.root=ERROR",
                        "--KAKAO_CLIENT_ID=test-kakao-client", "--KAKAO_CLIENT_SECRET=",
                        "--GOOGLE_CLIENT_ID=test-google-client", "--GOOGLE_CLIENT_SECRET=test-google-secret",
                        "--OAUTH_CALLBACK_BASE_URL=http://client.test:8080"));
        String messages = allMessages(failure);
        assertTrue(messages.contains("KAKAO_CLIENT_SECRET"));
        assertFalse(messages.contains("test-kakao-client"));
        assertFalse(messages.contains("test-google-secret"));
    }

    private ConfigurableApplicationContext start(MockProviderUris mockUris) {
        return new SpringApplicationBuilder(YutmaruApplication.class)
                .profiles("local", "oauth")
                .run("--server.port=0", "--logging.level.root=ERROR",
                        "--KAKAO_CLIENT_ID=test-kakao-client", "--KAKAO_CLIENT_SECRET=test-kakao-secret",
                        "--GOOGLE_CLIENT_ID=test-google-client", "--GOOGLE_CLIENT_SECRET=test-google-secret",
                        "--OAUTH_CALLBACK_BASE_URL=http://client.test:8080",
                        "--spring.security.oauth2.client.provider.kakao.authorization-uri=" + mockUris.kakaoAuthorization(),
                        "--spring.security.oauth2.client.provider.kakao.token-uri=" + mockUris.kakaoToken(),
                        "--spring.security.oauth2.client.provider.kakao.user-info-uri=" + mockUris.kakaoUserInfo(),
                        "--spring.security.oauth2.client.provider.google.authorization-uri=" + mockUris.googleAuthorization(),
                        "--spring.security.oauth2.client.provider.google.issuer-uri=" + mockUris.googleIssuer(),
                        "--spring.security.oauth2.client.provider.google.token-uri=" + mockUris.googleToken(),
                        "--spring.security.oauth2.client.provider.google.user-info-uri=" + mockUris.googleUserInfo(),
                        "--spring.security.oauth2.client.provider.google.jwk-set-uri=" + mockUris.googleJwkSet());
    }

    private static HttpServer mockOAuthServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        for (String path : new String[] {"/kakao/authorize", "/kakao/token", "/kakao/userinfo",
                "/google/authorize", "/google/token", "/google/userinfo", "/google/jwks"}) {
            server.createContext(path, exchange -> {
                exchange.sendResponseHeaders(501, -1);
                exchange.close();
            });
        }
        server.createContext("/.well-known/openid-configuration", exchange -> {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String metadata = "{"
                    + "\"issuer\":\"" + base + "\","
                    + "\"authorization_endpoint\":\"" + base + "/google/authorize\","
                    + "\"token_endpoint\":\"" + base + "/google/token\","
                    + "\"userinfo_endpoint\":\"" + base + "/google/userinfo\","
                    + "\"jwks_uri\":\"" + base + "/google/jwks\","
                    + "\"response_types_supported\":[\"code\"],"
                    + "\"subject_types_supported\":[\"public\"],"
                    + "\"id_token_signing_alg_values_supported\":[\"RS256\"]"
                    + "}";
            byte[] body = metadata.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        return server;
    }

    private static MockProviderUris mockProviderUris(HttpServer server) {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        return new MockProviderUris(base, base + "/.well-known/openid-configuration",
                base + "/kakao/authorize", base + "/kakao/token", base + "/kakao/userinfo",
                base + "/google/authorize", base + "/google/token", base + "/google/userinfo", base + "/google/jwks");
    }

    private static void assertProviderUrisAreLocal(ConfigurableApplicationContext context, MockProviderUris expected) {
        ClientRegistrationRepository registrations = context.getBean(ClientRegistrationRepository.class);
        var kakao = registrations.findByRegistrationId("kakao");
        var google = registrations.findByRegistrationId("google");
        assertNotNull(kakao);
        assertNotNull(google);
        assertLoopback(expected.googleIssuer());
        assertLoopback(expected.googleMetadata());
        assertLoopback(expected.kakaoAuthorization());
        assertLoopback(expected.kakaoToken());
        assertLoopback(expected.kakaoUserInfo());
        assertLoopback(expected.googleAuthorization());
        assertLoopback(expected.googleToken());
        assertLoopback(expected.googleUserInfo());
        assertLoopback(expected.googleJwkSet());
        assertEquals(expected.kakaoAuthorization(), kakao.getProviderDetails().getAuthorizationUri());
        assertEquals(expected.kakaoToken(), kakao.getProviderDetails().getTokenUri());
        assertEquals(expected.kakaoUserInfo(), kakao.getProviderDetails().getUserInfoEndpoint().getUri());
        assertEquals(expected.googleAuthorization(), google.getProviderDetails().getAuthorizationUri());
        assertEquals(expected.googleIssuer(), google.getProviderDetails().getIssuerUri());
        assertEquals(expected.googleToken(), google.getProviderDetails().getTokenUri());
        assertEquals(expected.googleUserInfo(), google.getProviderDetails().getUserInfoEndpoint().getUri());
        assertEquals(expected.googleJwkSet(), google.getProviderDetails().getJwkSetUri());
    }

    private static void assertLoopback(String endpoint) {
        URI uri = URI.create(endpoint);
        assertEquals("http", uri.getScheme());
        assertEquals("127.0.0.1", uri.getHost());
    }

    private record MockProviderUris(String googleIssuer, String googleMetadata,
            String kakaoAuthorization, String kakaoToken, String kakaoUserInfo,
            String googleAuthorization, String googleToken, String googleUserInfo, String googleJwkSet) {}

    private static HttpResponse<String> get(String url, String cookie) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET();
        if (cookie != null) request.header("Cookie", cookie);
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String base(ConfigurableApplicationContext context) {
        return "http://localhost:" + ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    private static String cookie(HttpResponse<?> response, String name) {
        return response.headers().allValues("Set-Cookie").stream()
                .map(value -> value.split(";", 2)[0]).filter(value -> value.startsWith(name + "="))
                .findFirst().orElse(null);
    }

    private static Map<String, String> query(URI uri) {
        return Arrays.stream(uri.getRawQuery().split("&"))
                .map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(pair -> decode(pair[0]), pair -> pair.length == 1 ? "" : decode(pair[1])));
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static String allMessages(Throwable failure) {
        StringBuilder result = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            result.append(cause.getMessage()).append('\n');
        }
        return result.toString();
    }
}
