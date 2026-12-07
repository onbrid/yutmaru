package com.onbrid.yutmaru.account;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** Links identities that have already been authenticated by a trusted server-side verifier. */
@Service
@Profile({"local", "db"})
public class AccountLinkService {
    private final AccountRepository repository;
    private final SecureRandom random;

    @Autowired
    public AccountLinkService(AccountRepository repository) {
        this(repository, new SecureRandom());
    }

    AccountLinkService(AccountRepository repository, SecureRandom random) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.random = Objects.requireNonNull(random, "random");
    }

    public Account linkOrCreate(VerifiedIdentity identity) {
        Objects.requireNonNull(identity, "identity");
        return repository.find(identity).orElseGet(() -> createOrReuse(identity));
    }

    private Account createOrReuse(VerifiedIdentity identity) {
        try {
            return repository.create(identity, newNickname());
        } catch (IdentityAlreadyLinkedException concurrentLink) {
            return repository.find(identity).orElseThrow(() -> concurrentLink);
        }
    }

    private String newNickname() {
        byte[] suffix = new byte[8];
        random.nextBytes(suffix);
        return "윷친구" + HexFormat.of().formatHex(suffix);
    }
}
