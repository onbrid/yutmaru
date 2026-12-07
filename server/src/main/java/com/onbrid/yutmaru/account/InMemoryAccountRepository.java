package com.onbrid.yutmaru.account;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

/** Process-local account store for RDS-free development and tests. */
@Repository
@Profile("local")
public class InMemoryAccountRepository implements AccountRepository {
    private final Map<VerifiedIdentity, Account> accounts = new HashMap<>();
    private final AtomicLong nextId = new AtomicLong(1);

    @Override
    public synchronized Optional<Account> find(VerifiedIdentity identity) {
        return Optional.ofNullable(accounts.get(identity));
    }

    @Override
    public synchronized Account create(VerifiedIdentity identity, String nickname) {
        if (accounts.containsKey(identity)) throw new IdentityAlreadyLinkedException();
        Account created = new Account(nextId.getAndIncrement(), nickname);
        accounts.put(identity, created);
        return created;
    }
}
