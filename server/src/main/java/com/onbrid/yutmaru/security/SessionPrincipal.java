package com.onbrid.yutmaru.security;

import com.onbrid.yutmaru.session.AuthenticatedSession;

/** Application identity established only after the opaque cookie token is verified. */
public record SessionPrincipal(long userId, AuthenticatedSession session) {
    public SessionPrincipal {
        if (userId <= 0 || session == null || userId != session.userId()) {
            throw new IllegalArgumentException("session principal is invalid");
        }
    }
}
