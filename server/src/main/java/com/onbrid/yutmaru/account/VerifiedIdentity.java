package com.onbrid.yutmaru.account;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** An OAuth identity whose provider response has already been verified by the server. */
public record VerifiedIdentity(Provider provider, String subject) {
    public static final int MAX_SUBJECT_BYTES = 320;

    public VerifiedIdentity {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(subject, "subject");
        if (subject.isEmpty()) throw new IllegalArgumentException("Provider subject must not be empty");
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(subject));
            if (encoded.remaining() > MAX_SUBJECT_BYTES) {
                throw new IllegalArgumentException("Provider subject exceeds 320 UTF-8 bytes");
            }
        } catch (CharacterCodingException malformed) {
            throw new IllegalArgumentException("Provider subject is not valid Unicode", malformed);
        }
    }

    public byte[] subjectBytes() {
        return subject.getBytes(StandardCharsets.UTF_8);
    }

    public enum Provider {
        KAKAO,
        GOOGLE
    }
}
