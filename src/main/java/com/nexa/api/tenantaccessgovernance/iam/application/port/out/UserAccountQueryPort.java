package com.nexa.api.tenantaccessgovernance.iam.application.port.out;

import com.nexa.api.tenantaccessgovernance.iam.application.model.LoginIdentifier;
import com.nexa.api.tenantaccessgovernance.iam.application.model.StoredUserAccount;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.UserAccount;
import com.nexa.api.tenantaccessgovernance.iam.domain.publicapi.UserAccountId;

import java.util.Optional;

public interface UserAccountQueryPort {
	Optional<StoredUserAccount> findByLogin(LoginIdentifier login);

	/** Holds the identity lock while establishing a session or ticket from a verified password. */
	default boolean lockCurrentCredentials(StoredUserAccount stored) { return true; }

	default Optional<UserAccount> findById(UserAccountId userAccountId) { return Optional.empty(); }

	/** Serializes establishing a session from a pending access-context ticket with credential changes. */
	default Optional<UserAccount> findByIdForUpdate(UserAccountId userAccountId) { return findById(userAccountId); }
}
