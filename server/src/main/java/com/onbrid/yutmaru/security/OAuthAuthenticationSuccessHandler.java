package com.onbrid.yutmaru.security;

import com.onbrid.yutmaru.account.Account;
import com.onbrid.yutmaru.account.AccountLinkService;
import com.onbrid.yutmaru.account.VerifiedIdentity;
import com.onbrid.yutmaru.session.IssuedSession;
import com.onbrid.yutmaru.session.SessionService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.util.StringUtils;

/** Bridges a provider-validated login to Yutmaru's own account and session boundary. */
public final class OAuthAuthenticationSuccessHandler implements AuthenticationSuccessHandler {
    private static final String CALLBACK_PATH = "/auth/callback";

    private final AccountLinkService accounts;
    private final SessionService sessions;
    private final SessionCookie sessionCookie;
    private final CookieCsrfTokenRepository csrfTokens;
    private final URI frontendBase;

    public OAuthAuthenticationSuccessHandler(AccountLinkService accounts, SessionService sessions,
            SessionCookie sessionCookie, CookieCsrfTokenRepository csrfTokens, String frontendBaseUrl) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.sessionCookie = sessionCookie;
        this.csrfTokens = csrfTokens;
        this.frontendBase = validateFrontendBase(frontendBaseUrl);
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
            Authentication authentication) throws IOException, ServletException {
        IssuedSession issued = null;
        try {
            VerifiedIdentity identity = verifiedIdentity(authentication);
            Account account = accounts.linkOrCreate(identity);
            issued = sessions.issue(account.userId());

            response.addHeader(HttpHeaders.SET_COOKIE, sessionCookie.issued(issued.token()).toString());
            // OAuth state/nonce lived in this temporary browser session. Do not retain it
            // after exchanging authentication for Yutmaru's independent app session.
            csrfTokens.saveToken(null, request, response);
            var temporarySession = request.getSession(false);
            if (temporarySession != null) {
                temporarySession.invalidate();
                response.addHeader(HttpHeaders.SET_COOKIE, expiredTemporarySessionCookie());
            }
            SecurityContextHolder.clearContext();
            redirect(response, "success");
        } catch (RuntimeException rejected) {
            // Provider attributes and persistence errors are deliberately not exposed.
            if (issued != null) {
                try {
                    sessions.revoke(issued.token());
                } finally {
                    response.addHeader(HttpHeaders.SET_COOKIE, sessionCookie.cleared().toString());
                }
            }
            fail(request, response);
        }
    }

    private static VerifiedIdentity verifiedIdentity(Authentication authentication) {
        if (!(authentication instanceof OAuth2AuthenticationToken oauth)) {
            throw new IllegalArgumentException("Unsupported OAuth authentication");
        }
        String registrationId = oauth.getAuthorizedClientRegistrationId();
        OAuth2User principal = oauth.getPrincipal();
        if ("google".equals(registrationId) && principal instanceof OidcUser oidcUser) {
            return new VerifiedIdentity(VerifiedIdentity.Provider.GOOGLE, requireSubject(oidcUser.getSubject()));
        }
        if ("kakao".equals(registrationId) && !(principal instanceof OidcUser)) {
            Object rawSubject = principal.getAttributes().get("id");
            String subject = rawSubject instanceof String value ? value
                    : rawSubject instanceof Number value ? value.toString() : null;
            return new VerifiedIdentity(VerifiedIdentity.Provider.KAKAO, requireSubject(subject));
        }
        throw new IllegalArgumentException("Unsupported OAuth provider or principal");
    }

    private static String requireSubject(String subject) {
        if (!StringUtils.hasText(subject)) throw new IllegalArgumentException("Missing provider subject");
        return subject;
    }

    private void fail(HttpServletRequest request, HttpServletResponse response) throws IOException {
        SecurityContextHolder.clearContext();
        var temporarySession = request.getSession(false);
        if (temporarySession != null) {
            temporarySession.invalidate();
            response.addHeader(HttpHeaders.SET_COOKIE, expiredTemporarySessionCookie());
        }
        try {
            csrfTokens.saveToken(null, request, response);
        } catch (RuntimeException ignored) {
            // Keep the callback response generic even if cookie cleanup itself fails.
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        redirect(response, "failed");
    }

    private void redirect(HttpServletResponse response, String status) throws IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        String base = frontendBase.toString();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        response.sendRedirect(base + CALLBACK_PATH + "?status=" + status);
    }

    private String expiredTemporarySessionCookie() {
        return "JSESSIONID=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"
                + (sessionCookie.isSecure() ? "; Secure" : "");
    }

    private static URI validateFrontendBase(String value) {
        URI uri = URI.create(value);
        if (!uri.isAbsolute() || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("OAuth frontend base URL must be a fixed absolute HTTP(S) URL");
        }
        return uri;
    }
}
