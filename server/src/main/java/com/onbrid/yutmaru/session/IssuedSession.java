package com.onbrid.yutmaru.session;

import java.util.Objects;

/** The raw bearer token is returned once to its caller and is never part of toString output. */
public final class IssuedSession {
    private final String token;
    private final AuthenticatedSession session;

    IssuedSession(String token, AuthenticatedSession session) {
        this.token = Objects.requireNonNull(token, "token");
        this.session = Objects.requireNonNull(session, "session");
    }

    public String token() { return token; }

    public AuthenticatedSession session() { return session; }

    @Override
    public String toString() {
        return "IssuedSession[token=<redacted>, session=" + session + "]";
    }
}
