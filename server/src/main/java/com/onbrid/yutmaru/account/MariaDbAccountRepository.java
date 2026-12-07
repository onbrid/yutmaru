package com.onbrid.yutmaru.account;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** V1-backed account adapter. It never links a local system owner to an external identity. */
@Repository
@Profile("db")
public class MariaDbAccountRepository implements AccountRepository {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public MariaDbAccountRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public Optional<Account> find(VerifiedIdentity identity) {
        List<Account> matches = jdbc.query("SELECT u.id, u.nickname FROM login_identity i "
                        + "JOIN app_user u ON u.id = i.user_id WHERE i.provider = ? AND i.subject_key = ?",
                (row, index) -> new Account(row.getLong("id"), row.getString("nickname")),
                identity.provider().name(), identity.subjectBytes());
        return matches.stream().findFirst();
    }

    @Override
    public Account create(VerifiedIdentity identity, String nickname) {
        if (nickname == null || nickname.isBlank() || nickname.length() > 40) {
            throw new IllegalArgumentException("nickname must contain 1 to 40 characters");
        }
        try {
            return transactions.execute(status -> {
                KeyHolder key = new GeneratedKeyHolder();
                jdbc.update(connection -> {
                    PreparedStatement statement = connection.prepareStatement(
                            "INSERT INTO app_user (nickname) VALUES (?)", Statement.RETURN_GENERATED_KEYS);
                    statement.setString(1, nickname);
                    return statement;
                }, key);
                Number generatedId = key.getKey();
                if (generatedId == null) throw new IllegalStateException("app_user insert returned no id");
                long userId = generatedId.longValue();
                jdbc.update("INSERT INTO login_identity (provider, subject_key, user_id, password_hash) "
                                + "VALUES (?, ?, ?, NULL)",
                        identity.provider().name(), identity.subjectBytes(), userId);
                return new Account(userId, nickname);
            });
        } catch (DuplicateKeyException duplicate) {
            throw new IdentityAlreadyLinkedException(duplicate);
        }
    }
}
