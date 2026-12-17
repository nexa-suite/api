package com.nexa.api.tenantaccessgovernance.iam.infrastructure.persistence.jpa;

import com.nexa.api.tenantaccessgovernance.iam.application.model.AccessPolicy;
import com.nexa.api.tenantaccessgovernance.iam.application.model.AuthenticationSubject;
import com.nexa.api.tenantaccessgovernance.iam.application.model.IssuedAuthenticationTokens;
import com.nexa.api.tenantaccessgovernance.iam.application.model.RefreshRotation;
import com.nexa.api.tenantaccessgovernance.iam.application.model.SessionRecord;
import com.nexa.api.tenantaccessgovernance.iam.application.port.out.AccessPolicyPort;
import com.nexa.api.tenantaccessgovernance.iam.application.port.out.SessionPort;
import com.nexa.api.tenantaccessgovernance.iam.domain.publicapi.ClientSurface;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.session.AuthenticationSession;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.session.RefreshTokenFamilyId;
import com.nexa.api.tenantaccessgovernance.iam.domain.publicapi.SessionId;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.EmailAddress;
import com.nexa.api.tenantaccessgovernance.iam.domain.model.useraccount.UserAccountStatus;
import com.nexa.api.tenantaccessgovernance.iam.domain.publicapi.UserAccountId;
import com.nexa.api.tenantaccessgovernance.iam.infrastructure.persistence.IamUserSecurityLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.stereotype.Repository;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

@Repository
@Profile("!test")
public class JpaSessionAdapter implements SessionPort {
	private final RefreshSessionJpaRepository sessions;
	private final UserAccountJpaRepository users;
	private final AccessPolicyPort accessPolicies;
	private final JdbcTemplate jdbc;
	private final JwtDecoder decoder;
	private final Duration accessTokenTtl;

	public JpaSessionAdapter(RefreshSessionJpaRepository sessions, UserAccountJpaRepository users, AccessPolicyPort accessPolicies,
			JdbcTemplate jdbc, JwtDecoder decoder,
			@Value("${nexa.security.access-token-ttl:PT15M}") Duration accessTokenTtl) {
		this.sessions = sessions;
		this.users = users;
		this.accessPolicies = accessPolicies;
		this.jdbc = jdbc;
		this.decoder = decoder;
		this.accessTokenTtl = accessTokenTtl;
	}

	@Override
	@Transactional
	public SessionRecord start(AuthenticationSession session, AuthenticationSubject subject, IssuedAuthenticationTokens tokens) {
		sessions.save(RefreshSessionJpaEntity.from(new SessionRecord(session, subject, tokens), sha256(tokens.refreshToken())));
		return new SessionRecord(session, subject, tokens);
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<SessionRecord> findByAccessToken(String accessToken) {
		return findByAccessToken(accessToken, false);
	}

	@Override
	@Transactional
	public Optional<SessionRecord> findByAccessTokenForUpdate(String accessToken) {
		return findByAccessToken(accessToken, true);
	}

	private Optional<SessionRecord> findByAccessToken(String accessToken, boolean lock) {
		Jwt jwt;
		UUID sessionId;
		try {
			jwt = decoder.decode(accessToken);
			String value = jwt.getClaimAsString("sid");
			if (value == null) return Optional.empty();
			sessionId = UUID.fromString(value);
		} catch (RuntimeException exception) {
			return Optional.empty();
		}
		if (lock) {
			UUID userId = sessions.findUserId(sessionId).orElse(null);
			if (userId == null || IamUserSecurityLock.lock(jdbc, userId).orElse(null) != UserAccountStatus.ACTIVE) {
				return Optional.empty();
			}
		}
		return (lock ? sessions.findByIdForUpdate(sessionId) : sessions.findById(sessionId))
				.flatMap(entity -> toRecord(entity, accessToken, null, jwt.getIssuedAt(), jwt.getExpiresAt()));
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<SessionRecord> findBySessionId(SessionId sessionId) {
		try {
			return sessions.findById(UUID.fromString(sessionId.value())).flatMap(this::toValidationRecord);
		} catch (RuntimeException exception) {
			return Optional.empty();
		}
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<SessionRecord> findByRefreshToken(String refreshToken) {
		return sessions.findByTokenHash(sha256(refreshToken)).flatMap(entity -> toRefreshRecord(entity, refreshToken));
	}

	@Override
	@Transactional
	public RefreshRotation rotateRefreshToken(String presentedRefreshToken, SessionRecord replacement, Instant rotatedAt) {
		UUID userId = UUID.fromString(replacement.session().userAccountId().value());
		var status = IamUserSecurityLock.lock(jdbc, userId).orElse(null);
		Optional<RefreshSessionJpaEntity> current = sessions.findByTokenHashForUpdate(sha256(presentedRefreshToken), userId);
		if (current.isEmpty()) return RefreshRotation.invalid();
		RefreshSessionJpaEntity entity = current.get();
		if (entity.getRevokedAt() != null || sessions.existsByFamilyIdAndFamilyRevokedAtIsNotNull(entity.getFamilyId())) {
			return RefreshRotation.reused();
		}
		if (status != UserAccountStatus.ACTIVE || !entity.getExpiresAt().isAfter(rotatedAt)) return RefreshRotation.invalid();
		entity.rotateTo(UUID.fromString(replacement.session().id().value()), rotatedAt);
		sessions.save(entity);
		sessions.save(RefreshSessionJpaEntity.from(replacement, sha256(replacement.refreshToken())));
		return RefreshRotation.rotated(replacement);
	}

	@Override
	@Transactional
	public void revoke(SessionId sessionId, Instant revokedAt) {
		UUID id = UUID.fromString(sessionId.value());
		sessions.findUserId(id).ifPresent(userId -> {
			if (IamUserSecurityLock.lock(jdbc, userId).isPresent()) {
				jdbc.update("""
						update iam.refresh_session set revoked_at=?, version=version+1
						where id=? and user_id=? and revoked_at is null
						""", Timestamp.from(revokedAt), id, userId);
			}
		});
	}

	@Override
	@Transactional
	public void revoke(SessionId sessionId, UserAccountId userId, ClientSurface surface, Instant revokedAt) {
		UUID owner = UUID.fromString(userId.value());
		if (IamUserSecurityLock.lock(jdbc, owner).isEmpty()) return;
		UUID familyId = jdbc.query("""
				select family_id from iam.refresh_session where id=? and user_id=? and surface=?
				""", rs -> rs.next() ? rs.getObject(1, UUID.class) : null,
				UUID.fromString(sessionId.value()), owner, surface.name());
		if (familyId != null) revokeFamily(owner, familyId, revokedAt);
	}

	@Override
	@Transactional
	public void revokeFamily(RefreshTokenFamilyId familyId, Instant revokedAt) {
		UUID family = UUID.fromString(familyId.value());
		UUID owner = jdbc.query("select user_id from iam.refresh_session where family_id=? limit 1",
				rs -> rs.next() ? rs.getObject(1, UUID.class) : null, family);
		if (owner != null && IamUserSecurityLock.lock(jdbc, owner).isPresent()) revokeFamily(owner, family, revokedAt);
	}

	private void revokeFamily(UUID userId, UUID familyId, Instant revokedAt) {
		Timestamp timestamp = Timestamp.from(revokedAt);
		jdbc.update("""
				update iam.refresh_session
				set revoked_at=coalesce(revoked_at, ?), family_revoked_at=?, version=version+1
				where user_id=? and family_id=? and family_revoked_at is null
				""", timestamp, timestamp, userId, familyId);
	}

	@Override
	@Transactional(readOnly = true)
	public boolean isFamilyRevoked(RefreshTokenFamilyId familyId) {
		return sessions.existsByFamilyIdAndFamilyRevokedAtIsNotNull(UUID.fromString(familyId.value()));
	}

	@Override
	@Transactional(readOnly = true)
	public OptionalLong findAuthorizationVersion(SessionId sessionId) {
		try {
			return jdbc.query("select coalesce((select authorization_version from tenant_management.membership_authorization_state a where a.membership_id=m.id),m.version) "
					+ "from iam.refresh_session s join tenant_management.workspace_membership m on m.id=s.membership_id where s.id=?",
				rs -> rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty(), UUID.fromString(sessionId.value()));
		} catch (RuntimeException exception) {
			return OptionalLong.empty();
		}
	}

	private Optional<SessionRecord> toRecord(RefreshSessionJpaEntity entity, String accessToken, String refreshToken,
			Instant accessIssuedAt, Instant accessExpiresAt) {
		try {
			UserAccountId userId = new UserAccountId(entity.getUserId().toString());
			ClientSurface surface = ClientSurface.valueOf(entity.getSurface());
			AccessPolicy policy = accessPolicies.findForMembership(userId, entity.getMembershipId().toString(), surface).orElse(null);
			if (policy == null) return Optional.empty();
			var user = users.findById(entity.getUserId()).orElse(null);
			if (user == null || !"ACTIVE".equals(user.getStatus())) return Optional.empty();
			var subject = new AuthenticationSubject(userId, new EmailAddress(user.getEmail()), surface, policy);
			var session = AuthenticationSession.start(new SessionId(entity.getId().toString()), userId, surface,
					new RefreshTokenFamilyId(entity.getFamilyId().toString()), entity.getCreatedAt(), entity.getExpiresAt());
			if (entity.getRevokedAt() != null) session.revoke(entity.getRevokedAt());
			Instant issued = accessIssuedAt == null ? entity.getCreatedAt() : accessIssuedAt;
			Instant expires = accessExpiresAt == null ? issued.plus(accessTokenTtl) : accessExpiresAt;
			var tokens = new IssuedAuthenticationTokens(accessToken == null ? "persisted-access-token" : accessToken,
					refreshToken == null ? "persisted-refresh-token" : refreshToken, issued, expires, entity.getExpiresAt());
			return Optional.of(new SessionRecord(session, subject, tokens));
		} catch (RuntimeException exception) {
			return Optional.empty();
		}
	}

	/**
	 * Refresh-token lookup must preserve reuse detection even after the bound
	 * membership loses its active policy. The refresh service performs the active
	 * policy lookup only after this record has passed the revoked/expired checks.
	 */
	private Optional<SessionRecord> toRefreshRecord(RefreshSessionJpaEntity entity, String refreshToken) {
		try {
			UserAccountJpaEntity user = users.findById(entity.getUserId()).orElse(null);
			if (user == null) return Optional.empty();
			ClientSurface surface = ClientSurface.valueOf(entity.getSurface());
			AccessPolicy refreshPolicy = new AccessPolicy(surface, Set.of("SESSION_REFRESH"), Set.of(),
					null, null, null, null, entity.getMembershipId().toString(),
					user.getDisplayName(), user.getPreferredLanguage());
			AuthenticationSubject subject = new AuthenticationSubject(new UserAccountId(entity.getUserId().toString()),
					new EmailAddress(user.getEmail()), surface, refreshPolicy);
			AuthenticationSession session = AuthenticationSession.start(new SessionId(entity.getId().toString()),
					subject.userAccountId(), surface, new RefreshTokenFamilyId(entity.getFamilyId().toString()),
					entity.getCreatedAt(), entity.getExpiresAt());
			if (entity.getRevokedAt() != null) session.revoke(entity.getRevokedAt());
			IssuedAuthenticationTokens tokens = new IssuedAuthenticationTokens(refreshToken,
					refreshToken, entity.getCreatedAt(), entity.getCreatedAt().plus(accessTokenTtl), entity.getExpiresAt());
			return Optional.of(new SessionRecord(session, subject, tokens));
		} catch (RuntimeException exception) {
			return Optional.empty();
		}
	}

	/** Session validity is independent from current membership authorization. */
	private Optional<SessionRecord> toValidationRecord(RefreshSessionJpaEntity entity) {
		try {
			UserAccountJpaEntity user = users.findById(entity.getUserId()).orElse(null);
			if (user == null || !"ACTIVE".equals(user.getStatus())) return Optional.empty();
			ClientSurface surface = ClientSurface.valueOf(entity.getSurface());
			AccessPolicy policy = new AccessPolicy(surface, Set.of("SESSION_VALIDATION"), Set.of(), null, null, null, null,
				entity.getMembershipId().toString(), user.getDisplayName(), user.getPreferredLanguage());
			AuthenticationSubject subject = new AuthenticationSubject(new UserAccountId(entity.getUserId().toString()),
				new EmailAddress(user.getEmail()), surface, policy);
			AuthenticationSession session = AuthenticationSession.start(new SessionId(entity.getId().toString()), subject.userAccountId(),
				surface, new RefreshTokenFamilyId(entity.getFamilyId().toString()), entity.getCreatedAt(), entity.getExpiresAt());
			if (entity.getRevokedAt() != null) session.revoke(entity.getRevokedAt());
			Instant expires = entity.getCreatedAt().plus(accessTokenTtl);
			IssuedAuthenticationTokens tokens = new IssuedAuthenticationTokens("persisted-access-token", "persisted-refresh-token",
				entity.getCreatedAt(), expires, entity.getExpiresAt());
			return Optional.of(new SessionRecord(session, subject, tokens));
		} catch (RuntimeException exception) {
			return Optional.empty();
		}
	}

	private static String sha256(String value) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (Exception exception) {
			throw new IllegalStateException("Unable to hash session token", exception);
		}
	}
}
