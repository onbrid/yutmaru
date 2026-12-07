package com.onbrid.yutmaru.tournament;

public final class TournamentException extends RuntimeException {
    public enum Code {
        NOT_FOUND, FORBIDDEN, INVALID_REQUEST, IDEMPOTENCY_KEY_REUSED,
        REGISTRATION_CLOSED, TOURNAMENT_FULL, TOURNAMENT_CANCELLED, INVALID_TRANSITION, CHALLENGE_EXPIRED
    }

    private final Code code;

    public TournamentException(Code code) {
        super(code.name());
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
