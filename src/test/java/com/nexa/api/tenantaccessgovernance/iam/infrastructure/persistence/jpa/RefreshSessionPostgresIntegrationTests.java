package com.nexa.api.tenantaccessgovernance.iam.infrastructure.persistence.jpa;

import com.nexa.api.support.CentralMigrationTestBootstrap;
import com.nexa.api.tenantaccessgovernance.iam.application.exception.InvalidRefreshTokenException;
import com.nexa.api.tenantaccessgovernance.iam.application.exception.RefreshTokenReuseDetectedException;
import com.nexa.api.tenantaccessgovernance.iam.application.model.RefreshSessionCommand;
import com.nexa.api.tenantaccessgovernance.iam.application.model.SignInCommand;
import com.nexa.api.tenantaccessgovernance.iam.application.model.SignOutCommand;
import com.nexa.api.tenantaccessgovernance.iam.application.port.in.RefreshSessionUseCase;
import com.nexa.api.tenantaccessgovernance.iam.application.port.in.SignInUseCase;
import com.nexa.api.tenantaccessgovernance.iam.application.port.in.SignOutUseCase;
import com.nexa.api.tenantaccessgovernance.iam.domain.publicapi.ClientSurface;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("local")
@TestPropertySource(properties = {
		"spring.autoconfigure.exclude=",
		"nexa.security.reset.throttle-key=integration-reset-throttle-key-012345678901234567890123456789",
		"nexa.security.notification-outbox-key=integration-notification-outbox-key-012345678901234567890123456789",
		"nexa.security.system-operator-token=integration-system-operator-token-0123456789-abcdefghijklmnopqrstuvwxyz",
		"nexa.scheduling.enabled=false",
		"spring.modulith.moments.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RefreshSessionPostgresIntegrationTests {
	private static final String PASSWORD = "refresh-test-password";
	private static final String RUNTIME_PASSWORD = "test-only-runtime-password";

	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4-alpine")
			.withDatabaseName("nexa")
			.withUsername("nexa")
			.withPassword("test-only-password");

	@BeforeAll
	static void migrateWithRestrictedLogin() {
		CentralMigrationTestBootstrap.migrateToCurrent(POSTGRES);
	}

	@Autowired
	private SignInUseCase signIn;

	@Autowired
	private RefreshSessionUseCase refresh;

	@Autowired
	private SignOutUseCase signOut;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@DynamicPropertySource
	static void databaseProperties(DynamicPropertyRegistry registry) {
		registry.add("NEXA_DATABASE_URL", POSTGRES::getJdbcUrl);
		registry.add("NEXA_DATABASE_USERNAME", POSTGRES::getUsername);
		registry.add("NEXA_DATABASE_PASSWORD", POSTGRES::getPassword);
		registry.add("NEXA_DATABASE_RUNTIME_USERNAME", () -> "nexa_runtime");
		registry.add("NEXA_DATABASE_RUNTIME_PASSWORD", () -> RUNTIME_PASSWORD);
		registry.add("NEXA_DATABASE_MIGRATOR_USERNAME", () -> CentralMigrationTestBootstrap.MIGRATOR_USERNAME);
		registry.add("NEXA_DATABASE_MIGRATOR_PASSWORD", () -> CentralMigrationTestBootstrap.MIGRATOR_PASSWORD);
		registry.add("NEXA_WORKSPACE_SCOPE_READER_PASSWORD", () -> CentralMigrationTestBootstrap.WORKSPACE_SCOPE_READER_PASSWORD);
		registry.add("NEXA_INTERNAL_OPERATOR_DATABASE_PASSWORD",
				() -> CentralMigrationTestBootstrap.INTERNAL_OPERATOR_DATABASE_PASSWORD);
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("NEXA_FLYWAY_ENABLED", () -> "true");
		registry.add("nexa.jdbc.adapters-enabled", () -> "true");
		registry.add("nexa.security.allow-ephemeral-keys", () -> "true");
		registry.add("nexa.security.issuer", () -> "http://test.local");
		registry.add("nexa.security.audience", () -> "nexa-test");
		registry.add("nexa.security.refresh-token-ttl", () -> "PT30M");
		registry.add("NEXA_DEV_BOOTSTRAP_ENABLED", () -> "true");
		registry.add("NEXA_DEV_TENANT_NAME", () -> "ICISA Test");
		registry.add("NEXA_DEV_TENANT_SLUG", () -> "icisa-test");
		registry.add("NEXA_DEV_WORKSPACE_NAME", () -> "ICISA Test Workspace");
		registry.add("NEXA_DEV_WORKSPACE_SLUG", () -> "icisa-test");
		registry.add("NEXA_DEV_OWNER_EMAIL", () -> "owner@icisa-test.local");
		registry.add("NEXA_DEV_OWNER_PASSWORD", () -> PASSWORD);
		registry.add("NEXA_DEV_SALES_EMAIL", () -> "sales@icisa-test.local");
		registry.add("NEXA_DEV_SALES_PASSWORD", () -> PASSWORD);
		registry.add("NEXA_DEV_WAREHOUSE_EMAIL", () -> "warehouse@icisa-test.local");
		registry.add("NEXA_DEV_WAREHOUSE_PASSWORD", () -> PASSWORD);
		registry.add("NEXA_DEV_LOGISTICS_EMAIL", () -> "logistics@icisa-test.local");
		registry.add("NEXA_DEV_LOGISTICS_PASSWORD", () -> PASSWORD);
		registry.add("NEXA_DEV_BUYER_EMAIL", () -> "buyer@icisa-test.local");
		registry.add("NEXA_DEV_BUYER_PASSWORD", () -> PASSWORD);
	}

	@Test
    void refreshTokenReuseRevokesReplacementSessionFamily() {
		var first = signIn.signIn(new SignInCommand("owner@icisa-test.local", PASSWORD, "icisa-test", ClientSurface.PLATFORM));
		var replacement = refresh.refresh(new RefreshSessionCommand(first.refreshToken(), ClientSurface.PLATFORM));

		assertThatThrownBy(() -> refresh.refresh(new RefreshSessionCommand(first.refreshToken(), ClientSurface.PLATFORM)))
				.isInstanceOf(RefreshTokenReuseDetectedException.class);
		assertThatThrownBy(() -> refresh.refresh(new RefreshSessionCommand(replacement.refreshToken(), ClientSurface.PLATFORM)))
				.isInstanceOf(RefreshTokenReuseDetectedException.class);

		UUID familyId = jdbc.queryForObject("select family_id from iam.refresh_session where id = ?",
				UUID.class, UUID.fromString(first.sessionId().value()));
		Integer revokedSessions = jdbc.queryForObject(
				"select count(*) from iam.refresh_session where family_id = ? and revoked_at is not null",
				Integer.class, familyId);
        assertThat(revokedSessions).isEqualTo(2);
    }

    @Test
    void refreshTokenReuseIsDetectedAfterMembershipLosesItsActivePolicy() {
        var first = signIn.signIn(new SignInCommand("owner@icisa-test.local", PASSWORD, "icisa-test", ClientSurface.PLATFORM));
        var replacement = refresh.refresh(new RefreshSessionCommand(first.refreshToken(), ClientSurface.PLATFORM));
        UUID membershipId = jdbc.queryForObject("select membership_id from iam.refresh_session where id=?",
                UUID.class, UUID.fromString(first.sessionId().value()));
        jdbc.update("update tenant_management.workspace_membership set status='SUSPENDED' where id=?", membershipId);
        try {
            assertThatThrownBy(() -> refresh.refresh(new RefreshSessionCommand(first.refreshToken(), ClientSurface.PLATFORM)))
                    .isInstanceOf(RefreshTokenReuseDetectedException.class);
            assertThatThrownBy(() -> refresh.refresh(new RefreshSessionCommand(replacement.refreshToken(), ClientSurface.PLATFORM)))
                    .isInstanceOf(RefreshTokenReuseDetectedException.class);
        } finally {
            jdbc.update("update tenant_management.workspace_membership set status='ACTIVE' where id=?", membershipId);
        }
    }

	@Test
	void signOutWaitsForRotationAndRevokesThePersistedFamily() throws Exception {
		var login = new SignInCommand("owner@icisa-test.local", PASSWORD, "icisa-test", ClientSurface.PLATFORM);
		var original = signIn.signIn(login);
		var separate = signIn.signIn(login);
		var command = new SignOutCommand(original.sessionId(), original.userAccountId(), original.surface());
		var transaction = new TransactionTemplate(transactionManager);
		var beginRevocation = new CompletableFuture<Void>();
		var revokingBackend = new CompletableFuture<Integer>();
		try (var executor = Executors.newSingleThreadExecutor()) {
			var revocation = beginRevocation.thenRunAsync(() -> transaction.executeWithoutResult(status -> {
				revokingBackend.complete(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
				signOut.signOut(command);
			}), executor);
			var replacement = transaction.execute(status -> {
				var rotated = refresh.refresh(new RefreshSessionCommand(original.refreshToken(), ClientSurface.PLATFORM));
				Integer rotatingBackend = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
				beginRevocation.complete(null);
				Integer waitingBackend = revokingBackend.orTimeout(10, TimeUnit.SECONDS).join();
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
				boolean waiting = false;
				while (!revocation.isDone() && !waiting && System.nanoTime() < deadline) {
					waiting = Boolean.TRUE.equals(jdbc.queryForObject(
							"select ? = any(pg_blocking_pids(?))", Boolean.class, rotatingBackend, waitingBackend));
				}
				assertThat(waiting).as("sign-out waits for the rotation transaction to commit").isTrue();
				return rotated;
			});
			revocation.get(10, TimeUnit.SECONDS);

			UUID originalId = UUID.fromString(original.sessionId().value());
			UUID replacementId = UUID.fromString(replacement.sessionId().value());
			assertThat(jdbc.queryForList("""
					select id from iam.refresh_session
					where id in (?, ?) and revoked_at is not null and family_revoked_at is not null
					""", UUID.class, originalId, replacementId)).containsExactlyInAnyOrder(originalId, replacementId);
		}
		assertThat(refresh.refresh(new RefreshSessionCommand(separate.refreshToken(), ClientSurface.PLATFORM))).isNotNull();
	}

	@Test
	void disabledIdentityCannotRotateAnExistingSession() {
		var initial = signIn.signIn(new SignInCommand("owner@icisa-test.local", PASSWORD, "icisa-test", ClientSurface.PLATFORM));
		UUID userId = UUID.fromString(initial.userAccountId().value());
		jdbc.update("update iam.user_account set status='DISABLED' where id=?", userId);
		try {
			assertThatThrownBy(() -> refresh.refresh(new RefreshSessionCommand(initial.refreshToken(), ClientSurface.PLATFORM)))
					.isExactlyInstanceOf(InvalidRefreshTokenException.class);
			assertThat(jdbc.queryForObject("select replaced_by_session_id from iam.refresh_session where id=?",
					UUID.class, UUID.fromString(initial.sessionId().value()))).isNull();
		} finally {
			jdbc.update("update iam.user_account set status='ACTIVE' where id=?", userId);
		}
	}
}
