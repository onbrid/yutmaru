package com.onbrid.yutmaru.account;

public final class IdentityAlreadyLinkedException extends RuntimeException {
    public IdentityAlreadyLinkedException() {
        super("The provider identity was linked concurrently");
    }

    public IdentityAlreadyLinkedException(Throwable cause) {
        super("The provider identity was linked concurrently", cause);
    }
}
