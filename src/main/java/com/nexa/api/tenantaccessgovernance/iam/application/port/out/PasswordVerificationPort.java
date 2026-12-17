package com.nexa.api.tenantaccessgovernance.iam.application.port.out;

public interface PasswordVerificationPort extends PasswordVerificationPortContract {
	/** Spend the same verification work when no usable account was found. */
	void verifyUnmatchedAttempt(String rawPassword);
}
