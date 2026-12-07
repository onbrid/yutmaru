package com.onbrid.yutmaru.security;

import java.time.Duration;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
public class SessionCookie {
    public static final String NAME = "YUTMARU_SESSION";
    public static final String PATH = "/api";
    private final boolean secure;

    public SessionCookie(Environment environment) {
        String configured = environment.getProperty("yutmaru.auth.cookie.secure");
        this.secure = configured != null ? Boolean.parseBoolean(configured)
                : !environment.matchesProfiles("local");
    }

    public boolean isSecure() { return secure; }

    public ResponseCookie issued(String token) {
        return ResponseCookie.from(NAME, token).httpOnly(true).secure(secure)
                .sameSite("Lax").path(PATH).maxAge(Duration.ofDays(7)).build();
    }

    public ResponseCookie cleared() {
        return ResponseCookie.from(NAME, "").httpOnly(true).secure(secure)
                .sameSite("Lax").path(PATH).maxAge(Duration.ZERO).build();
    }
}
