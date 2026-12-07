package com.onbrid.yutmaru.tournament;

import java.util.Objects;

/** Stores only hashes and a response reference; the client-held capability is never stored in clear text. */
public record TournamentIdempotency(String keyHash, String requestHash, String registrationId,
                                    String responseType) {
    public TournamentIdempotency {
        Objects.requireNonNull(keyHash);
        Objects.requireNonNull(requestHash);
        Objects.requireNonNull(registrationId);
        Objects.requireNonNull(responseType);
    }
}
