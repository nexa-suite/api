package com.nexa.api.tenantaccessgovernance.iam.infrastructure.password;

import com.nexa.api.tenantaccessgovernance.iam.application.port.out.PasswordVerificationPort;
import com.nexa.api.tenantaccessgovernance.iam.application.port.out.PasswordHashPort;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.password.PasswordPolicyRules;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.util.Objects;
import java.util.UUID;

@Component
public final class BCryptPasswordVerifier implements PasswordVerificationPort, PasswordHashPort {
	private final BCryptPasswordEncoder encoder;
	private final String unmatchedHash;

	public BCryptPasswordVerifier() {
		this(new BCryptPasswordEncoder(12));
	}

	@Autowired
	public BCryptPasswordVerifier(@Value("${nexa.security.bcrypt-strength:12}") int strength) {
		this(new BCryptPasswordEncoder(strength));
	}

	public BCryptPasswordVerifier(BCryptPasswordEncoder encoder) {
		this.encoder = Objects.requireNonNull(encoder, "BCrypt encoder is required");
		this.unmatchedHash = encoder.encode(UUID.randomUUID().toString());
	}

	@Override
	public boolean matches(String rawPassword, String encodedPassword) {
		if (rawPassword == null || !PasswordPolicyRules.fitsHashInput(rawPassword)
				|| encodedPassword == null || encodedPassword.isBlank()) return false;
		try {
			return encoder.matches(rawPassword, encodedPassword);
		} catch (IllegalArgumentException exception) {
			return false;
		}
	}

	@Override
	public void verifyUnmatchedAttempt(String rawPassword) {
		matches(rawPassword, unmatchedHash);
	}

	@Override
	public String encode(String rawPassword) {
		if (rawPassword == null || rawPassword.isBlank()) throw new IllegalArgumentException("Password is required");
		return encoder.encode(rawPassword);
	}
}
