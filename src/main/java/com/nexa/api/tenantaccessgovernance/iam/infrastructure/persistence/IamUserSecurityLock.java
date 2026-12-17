package com.nexa.api.tenantaccessgovernance.iam.infrastructure.persistence;

import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.UserAccountStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;
import java.util.UUID;

/** Serializes session and credential mutations for one identity. Acquire before locking any session or ticket row. */
public final class IamUserSecurityLock {
	private IamUserSecurityLock() { }

	public static Optional<UserAccountStatus> lock(JdbcTemplate jdbc, UUID userId) {
		if (!TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("IAM identity lock requires a transaction");
		}
		return jdbc.query("select status from iam.user_account where id=? for no key update",
				rs -> rs.next() ? Optional.of(UserAccountStatus.valueOf(rs.getString(1))) : Optional.empty(), userId);
	}
}
