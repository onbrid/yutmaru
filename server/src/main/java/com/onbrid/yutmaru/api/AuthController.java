package com.onbrid.yutmaru.api;

import com.onbrid.yutmaru.security.SessionCookie;
import com.onbrid.yutmaru.security.SessionPrincipal;
import com.onbrid.yutmaru.session.SessionService;
import java.time.Instant;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final SessionService sessions;
    private final SessionCookie cookie;

    public AuthController(SessionService sessions, SessionCookie cookie) {
        this.sessions = sessions;
        this.cookie = cookie;
    }

    @GetMapping("/csrf")
    public ResponseEntity<Void> csrf(CsrfToken csrfToken) {
        csrfToken.getToken();
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/session")
    public SessionView session(@AuthenticationPrincipal SessionPrincipal principal) {
        return new SessionView(principal.userId(), principal.session().expiresAt());
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie current : cookies) {
                if (SessionCookie.NAME.equals(current.getName())) sessions.revoke(current.getValue());
            }
        }
        return ResponseEntity.status(HttpStatus.NO_CONTENT)
                .header(HttpHeaders.SET_COOKIE, cookie.cleared().toString()).build();
    }

    public record SessionView(long userId, Instant expiresAt) { }
}
