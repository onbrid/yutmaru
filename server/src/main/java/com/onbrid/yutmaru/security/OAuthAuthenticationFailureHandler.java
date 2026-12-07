package com.onbrid.yutmaru.security;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;

/** Clears transient authentication state and returns only a generic frontend result. */
public final class OAuthAuthenticationFailureHandler implements AuthenticationFailureHandler {
    private final CookieCsrfTokenRepository csrfTokens;
    private final String frontendCallbackUrl;
    private final SessionCookie sessionCookie;

    public OAuthAuthenticationFailureHandler(CookieCsrfTokenRepository csrfTokens,
            String frontendCallbackUrl, SessionCookie sessionCookie) {
        this.csrfTokens = csrfTokens;
        this.frontendCallbackUrl = frontendCallbackUrl;
        this.sessionCookie = sessionCookie;
    }

    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException exception) throws IOException, ServletException {
        SecurityContextHolder.clearContext();
        var temporarySession = request.getSession(false);
        if (temporarySession != null) {
            temporarySession.invalidate();
            response.addHeader(HttpHeaders.SET_COOKIE, "JSESSIONID=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"
                    + (sessionCookie.isSecure() ? "; Secure" : ""));
        }
        csrfTokens.saveToken(null, request, response);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.sendRedirect(frontendCallbackUrl + "?status=failed");
    }
}
