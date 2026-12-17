package com.nexa.api.tenantaccessgovernance.iam.infrastructure.persistence.jpa;

import com.nexa.api.tenantaccessgovernance.iam.application.model.LoginIdentifier;
import com.nexa.api.tenantaccessgovernance.iam.application.model.StoredUserAccount;
import com.nexa.api.tenantaccessgovernance.iam.application.port.out.UserAccountRepository;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.DisplayName;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.EmailAddress;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.UserAccount;
import com.nexa.api.tenantaccessgovernance.iam.domain.publicapi.UserAccountId;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.UserAccountStatus;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.Username;
import com.nexa.api.tenantaccessgovernance.iam.infrastructure.persistence.IamUserSecurityLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.context.annotation.Profile;

import java.util.Optional;
import java.util.UUID;

@Repository
@Profile("!test")
public class UserAccountJpaAdapter implements UserAccountRepository {
	private final UserAccountJpaRepository accounts;
	private final PasswordCredentialJpaRepository credentials;
	private final JdbcTemplate jdbc;

	public UserAccountJpaAdapter(UserAccountJpaRepository accounts, PasswordCredentialJpaRepository credentials,
			JdbcTemplate jdbc) {
		this.accounts = accounts;
		this.credentials = credentials;
		this.jdbc = jdbc;
	}

	@Override
	public Optional<StoredUserAccount> findByLogin(LoginIdentifier login) {
		return accounts.findByNormalizedEmailOrNormalizedUsername(login.value(), login.value())
				.flatMap(account -> credentials.findById(account.getId()).map(credential ->
					new StoredUserAccount(toDomain(account), credential.getPasswordHash())));
	}

	@Override
	public boolean lockCurrentCredentials(StoredUserAccount stored) {
		UUID userId = UUID.fromString(stored.account().id().value());
		if (IamUserSecurityLock.lock(jdbc, userId).orElse(null) != UserAccountStatus.ACTIVE) return false;
		return Boolean.TRUE.equals(jdbc.query("select password_hash from iam.password_credential where user_id=?",
				rs -> rs.next() && stored.passwordHash().equals(rs.getString(1)), userId));
	}

	@Override
	public Optional<UserAccount> findById(UserAccountId userAccountId) {
		try {
			return accounts.findById(UUID.fromString(userAccountId.value())).map(UserAccountJpaAdapter::toDomain);
		} catch (IllegalArgumentException exception) {
			return Optional.empty();
		}
	}

	@Override
	public Optional<UserAccount> findByIdForUpdate(UserAccountId userAccountId) {
		if (IamUserSecurityLock.lock(jdbc, UUID.fromString(userAccountId.value())).orElse(null) != UserAccountStatus.ACTIVE) {
			return Optional.empty();
		}
		return findById(userAccountId);
	}

	private static UserAccount toDomain(UserAccountJpaEntity entity) {
		UserAccount account = UserAccount.create(new UserAccountId(entity.getId().toString()),
				new Username(entity.getUsername()), new EmailAddress(entity.getEmail()), new DisplayName(entity.getDisplayName()));
		if (UserAccountStatus.SUSPENDED.name().equals(entity.getStatus())) account.suspend();
		if (UserAccountStatus.DISABLED.name().equals(entity.getStatus())) account.disable();
		return account;
	}
}
