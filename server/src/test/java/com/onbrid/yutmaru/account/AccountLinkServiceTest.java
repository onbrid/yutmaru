package com.onbrid.yutmaru.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AccountLinkServiceTest {
    @Test
    void createsOnceAndReusesAccountAndNicknameForRepeatedIdentity() {
        InMemoryAccounts repository = new InMemoryAccounts();
        AccountLinkService service = new AccountLinkService(repository);
        VerifiedIdentity identity = new VerifiedIdentity(VerifiedIdentity.Provider.KAKAO, "Subject-AbC");

        Account created = service.linkOrCreate(identity);
        Account retried = service.linkOrCreate(identity);

        assertEquals(created, retried);
        assertEquals(1, repository.accounts.size());
        assertEquals(1, repository.createCount);
    }

    @Test
    void treatsProviderSubjectAsCaseSensitiveOpaqueValue() {
        InMemoryAccounts repository = new InMemoryAccounts();
        AccountLinkService service = new AccountLinkService(repository);

        Account upper = service.linkOrCreate(new VerifiedIdentity(VerifiedIdentity.Provider.GOOGLE, "User-1"));
        Account lower = service.linkOrCreate(new VerifiedIdentity(VerifiedIdentity.Provider.GOOGLE, "user-1"));

        org.junit.jupiter.api.Assertions.assertNotEquals(upper.userId(), lower.userId());
    }

    @Test
    void rejectsEmptyOversizedAndMalformedSubject() {
        assertThrows(IllegalArgumentException.class,
                () -> new VerifiedIdentity(VerifiedIdentity.Provider.KAKAO, ""));
        assertThrows(IllegalArgumentException.class,
                () -> new VerifiedIdentity(VerifiedIdentity.Provider.KAKAO, "가".repeat(107)));
        assertThrows(IllegalArgumentException.class,
                () -> new VerifiedIdentity(VerifiedIdentity.Provider.KAKAO, "\uD800"));
    }

    @Test
    void rejectsUnsupportedProvider() {
        assertThrows(IllegalArgumentException.class, () -> VerifiedIdentity.Provider.valueOf("EMAIL"));
    }

    private static final class InMemoryAccounts implements AccountRepository {
        private final Map<VerifiedIdentity, Account> accounts = new HashMap<>();
        private int createCount;

        @Override
        public Optional<Account> find(VerifiedIdentity identity) {
            return Optional.ofNullable(accounts.get(identity));
        }

        @Override
        public Account create(VerifiedIdentity identity, String nickname) {
            createCount++;
            Account created = new Account(createCount, nickname);
            accounts.put(identity, created);
            return created;
        }
    }
}
