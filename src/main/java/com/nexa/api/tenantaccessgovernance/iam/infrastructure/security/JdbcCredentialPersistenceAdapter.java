package com.nexa.api.tenantaccessgovernance.iam.infrastructure.security;

import com.nexa.api.tenantaccessgovernance.iam.application.port.out.CredentialPersistencePort;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.UserAccountStatus;
import com.nexa.api.tenantaccessgovernance.iam.infrastructure.persistence.IamUserSecurityLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix = "nexa.jdbc", name = "adapters-enabled", havingValue = "true", matchIfMissing = true)
public final class JdbcCredentialPersistenceAdapter implements CredentialPersistencePort {
    private final JdbcTemplate jdbc;
    public JdbcCredentialPersistenceAdapter(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override public Optional<CredentialRecord> findActiveByUserIdForUpdate(UUID userId) {
        if (IamUserSecurityLock.lock(jdbc, userId).orElse(null) != UserAccountStatus.ACTIVE) return Optional.empty();
        return jdbc.query("select u.id,u.email,c.password_hash from iam.user_account u join iam.password_credential c on c.user_id=u.id where u.id=?",
                (rs, row) -> new CredentialRecord(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)), userId).stream().findFirst();
    }

    @Override public Optional<CredentialRecord> findActiveByNormalizedEmailForUpdate(String normalizedEmail) {
        UUID userId = jdbc.query("select id from iam.user_account where normalized_email=?",
                rs -> rs.next() ? rs.getObject(1, UUID.class) : null, normalizedEmail);
        if (userId == null || IamUserSecurityLock.lock(jdbc, userId).orElse(null) != UserAccountStatus.ACTIVE) return Optional.empty();
        return jdbc.query("""
                select u.id,u.email,c.password_hash
                from iam.user_account u join iam.password_credential c on c.user_id=u.id
                where u.id=? and u.normalized_email=?
                """, (rs, row) -> new CredentialRecord(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)),
                userId, normalizedEmail).stream().findFirst();
    }

    @Override public void updateCredentialHash(UUID userId, String passwordHash, Instant changedAt) {
        if (jdbc.update("update iam.password_credential set password_hash=?,algorithm='bcrypt',changed_at=? where user_id=?", passwordHash, java.sql.Timestamp.from(changedAt), userId) != 1)
            throw new IllegalStateException("CREDENTIAL_NOT_FOUND");
    }
}
