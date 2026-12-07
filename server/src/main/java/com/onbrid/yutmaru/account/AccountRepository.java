package com.onbrid.yutmaru.account;

import java.util.Optional;

public interface AccountRepository {
    Optional<Account> find(VerifiedIdentity identity);

    /** Creates app_user and login_identity atomically, or signals a concurrent identity winner. */
    Account create(VerifiedIdentity identity, String nickname);
}
