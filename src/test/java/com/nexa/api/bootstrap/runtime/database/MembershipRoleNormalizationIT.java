package com.nexa.api.bootstrap.runtime.database;

import com.nexa.api.support.CentralMigrationTestBootstrap;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.AuthorizationResolutionRequest;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.access.EffectiveAuthorization;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.AccessPolicyViolation;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.TenantId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.UserId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.WorkspaceId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jdbc.JdbcAuthorizationResolutionAdapter;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class MembershipRoleNormalizationIT {
    private static final UUID COMPANY_OWNER = UUID.fromString("7b5832ae-264f-38a1-8ee6-334bc641e42b");
    private static final OffsetDateTime ASSIGNED_AT = OffsetDateTime.parse("2025-01-02T03:04:05Z");
    private static final String ASSIGN = """
            INSERT INTO tenant_management.membership_role (membership_id,role_id) VALUES (?,?)
            """;

    @Container
    static final PostgreSQLContainer DATABASE = new PostgreSQLContainer("postgres:18.4-alpine")
            .withDatabaseName("membership_roles").withUsername("fixture_admin").withPassword("test-only-fixture-admin");

    @Test
    void migratesExistingAssignmentsAndPreservesPermissionsTenantIsolationAndOwnerUniqueness() throws Exception {
        CentralMigrationTestBootstrap.migrateToMembershipRoleBaseline(DATABASE);
        try (Connection administrator = DATABASE.createConnection(""); Connection runtime = runtimeConnection()) {
            JdbcTemplate admin = jdbc(administrator);
            JdbcTemplate scoped = jdbc(runtime);
            TenantFixture a = seed(admin, "a");
            TenantFixture b = seed(admin, "b");
            JdbcAuthorizationResolutionAdapter authorization = new JdbcAuthorizationResolutionAdapter(scoped);

            scope(scoped, a);
            EffectiveAuthorization beforeA = authorization.resolve(a.request(a.owner()));
            scope(scoped, b);
            EffectiveAuthorization beforeB = authorization.resolve(b.request(b.owner()));
            assertThat(beforeA.permissionCodes()).contains("sales.order.cancel", "inventory.receive");
            assertThat(beforeB.permissionCodes()).contains("sales.order.cancel", "inventory.adjust")
                    .doesNotContain("inventory.receive");
            var legacy = admin.queryForList("""
                    SELECT * FROM tenant_management.membership_role_definition ORDER BY membership_id, role_id
                    """);

            // V203 could store a foreign custom role even though effective authorization
            // would hide it. V204 refuses to legitimize that historical row.
            assignLegacy(admin, a, a.owner(), b.customRole(), a.owner());
            assertThatThrownBy(() -> CentralMigrationTestBootstrap.migrateMembershipRoles(DATABASE))
                    .hasMessageContaining("V204 found a membership-role assignment with inconsistent scope");
            assertThat(admin.queryForObject("SELECT to_regclass('tenant_management.membership_role') IS NULL", Boolean.class))
                    .isTrue();
            admin.update("DELETE FROM tenant_management.membership_role_definition WHERE membership_id=? AND role_id=?",
                    a.owner(), b.customRole());
            scope(scoped, a);
            beforeA = authorization.resolve(a.request(a.owner()));

            CentralMigrationTestBootstrap.migrateMembershipRoles(DATABASE);
            com.nexa.api.support.NormalizationAudit.verify(admin, "central",
                    Set.of("tenant_management.membership_role", "tenant_management.membership_company_owner"));
            assertThat(admin.queryForList("""
                    SELECT * FROM tenant_management.membership_role_definition ORDER BY membership_id, role_id
                    """)).isEqualTo(legacy);
            assertThat(admin.queryForList("""
                    SELECT attname FROM pg_attribute
                    WHERE attrelid='tenant_management.membership_role'::regclass AND attnum>0 AND NOT attisdropped
                    """, String.class)).containsExactlyInAnyOrder(
                            "membership_id", "role_id", "assigned_by_membership_id", "assigned_at");

            assertThat(authorization.resolve(a.request(a.owner()))).isEqualTo(beforeA);
            assertThatThrownBy(() -> authorization.resolve(b.request(b.owner()))).isInstanceOf(AccessPolicyViolation.class);
            assertThat(visibleAssignments(scoped)).containsOnly(a.owner());
            scope(scoped, b);
            assertThat(authorization.resolve(b.request(b.owner()))).isEqualTo(beforeB);
            assertThatThrownBy(() -> authorization.resolve(a.request(a.owner()))).isInstanceOf(AccessPolicyViolation.class);
            assertThat(visibleAssignments(scoped)).containsOnly(b.owner());
            scoped.queryForList("SELECT set_config('app.current_tenant_id','',false)");
            assertThat(visibleAssignments(scoped)).isEmpty();

            scope(scoped, a);
            assertSqlState("23503", () -> scoped.update(ASSIGN, a.owner(), b.customRole()));
            assertSqlState("23503", () -> scoped.update(ASSIGN, b.member(), a.customRole()));
            assertSqlState("42501", () -> scoped.update("DELETE FROM tenant_management.membership_company_owner"));
            assertSqlState("23505", () -> scoped.update(ASSIGN, a.member(), COMPANY_OWNER));

            scoped.update(ASSIGN, a.member(), a.customRole());
            var granted = authorization.resolve(a.request(a.member()));
            assertThat(granted.permissionCodes()).contains("inventory.receive").doesNotContain("inventory.adjust");
            assertThat(authorization.resolve(a.request(a.owner()))).isEqualTo(beforeA);
            scoped.update("DELETE FROM tenant_management.membership_role_definition WHERE membership_id=?", a.member());
            assertThatThrownBy(() -> authorization.resolve(a.request(a.member()))).isInstanceOf(AccessPolicyViolation.class);
            assertThat(scoped.queryForObject("""
                    SELECT authorization_version FROM tenant_management.membership_authorization_state WHERE membership_id=?
                    """, Long.class, a.member())).isGreaterThan(granted.authorizationVersion());

            scoped.update("DELETE FROM tenant_management.membership_role_definition WHERE membership_id=? AND role_id=?",
                    a.owner(), COMPANY_OWNER);
            assertConcurrentOwnerClaims(a, scoped);
            scope(scoped, b);
            assertThat(authorization.resolve(b.request(b.owner()))).isEqualTo(beforeB);
        }
    }

    private static void assertConcurrentOwnerClaims(TenantFixture tenant, JdbcTemplate first) throws Exception {
        try (Connection competing = runtimeConnection(); var executor = Executors.newSingleThreadExecutor()) {
            JdbcTemplate second = jdbc(competing);
            scope(second, tenant);
            second.execute("SET lock_timeout = '10s'");
            int competingPid = second.queryForObject("SELECT pg_backend_pid()", Integer.class);
            first.execute("BEGIN");
            try {
                first.update(ASSIGN, tenant.owner(), COMPANY_OWNER);
                var attempt = executor.submit(
                        () -> assertSqlState("23505", () -> second.update(ASSIGN, tenant.member(), COMPANY_OWNER)));
                boolean blocked = false;
                for (int poll = 0; poll < 50 && !blocked; poll++) {
                    blocked = Boolean.TRUE.equals(first.queryForObject(
                            "SELECT pg_backend_pid() = ANY(pg_blocking_pids(?))", Boolean.class, competingPid));
                    if (!blocked) Thread.sleep(50);
                }
                assertThat(blocked).as("the first claim must hold the registry key while the second waits").isTrue();
                first.execute("COMMIT");
                attempt.get(8, TimeUnit.SECONDS);
            } finally {
                first.execute("ROLLBACK");
            }
        }
    }

    private static void assertSqlState(String expected, Runnable sql) {
        assertThatThrownBy(sql::run).rootCause().isInstanceOfSatisfying(SQLException.class,
                failure -> assertThat(failure.getSQLState()).isEqualTo(expected));
    }

    private static java.util.List<UUID> visibleAssignments(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT membership_id FROM tenant_management.membership_role", UUID.class);
    }

    private static TenantFixture seed(JdbcTemplate admin, String suffix) {
        var tenant = new TenantFixture(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        admin.update("""
                INSERT INTO tenant_management.tenant (id,name,slug,status,created_at,updated_at)
                VALUES (?, ?, ?, 'ACTIVE', now(), now())
                """, tenant.id(), "Fixture " + suffix, "v204-" + suffix);
        admin.update("""
                INSERT INTO tenant_management.workspace (id,tenant_id,name,slug,status,created_at,updated_at)
                VALUES (?, ?, 'Fixture workspace', ?, 'ACTIVE', now(), now())
                """, tenant.workspace(), tenant.id(), "v204-workspace-" + suffix);
        for (var member : Map.of(tenant.owner(), tenant.identity(), tenant.member(), tenant.memberIdentity()).entrySet()) {
            String email = member.getValue() + "@example.test";
            String username = member.getValue().toString();
            admin.update("""
                    INSERT INTO iam.user_account
                        (id,email,normalized_email,username,normalized_username,display_name,preferred_language,status,created_at,updated_at)
                    VALUES (?,?,?,?,?,'Fixture user','en','ACTIVE',now(),now())
                    """, member.getValue(), email, email, username, username);
            admin.update("""
                    INSERT INTO tenant_management.workspace_membership
                        (id,tenant_id,workspace_id,user_id,membership_type,status,created_at,updated_at)
                    VALUES (?,?,?,?,'INTERNAL','ACTIVE',now(),now())
                    """, member.getKey(), tenant.id(), tenant.workspace(), member.getValue());
        }
        admin.update("""
                INSERT INTO tenant_management.role_definition
                    (id,tenant_id,workspace_id,code,name,description,role_type,created_at,updated_at)
                VALUES (?,?,?,'fixture_role','Fixture role','Tenant-specific test permissions','CUSTOM',now(),now())
                """, tenant.customRole(), tenant.id(), tenant.workspace());
        admin.update("INSERT INTO tenant_management.role_permission (role_id,permission_key) VALUES (?,?)",
                tenant.customRole(), suffix.equals("a") ? "inventory.receive" : "inventory.adjust");
        assignLegacy(admin, tenant, tenant.owner(), COMPANY_OWNER, null);
        assignLegacy(admin, tenant, tenant.owner(), tenant.customRole(), tenant.owner());
        return tenant;
    }

    private static void assignLegacy(JdbcTemplate admin, TenantFixture tenant, UUID member, UUID role, UUID actor) {
        admin.update("""
                INSERT INTO tenant_management.membership_role_definition
                    (membership_id,tenant_id,workspace_id,role_id,assigned_by_membership_id,assigned_at)
                VALUES (?,?,?,?,?,?)
                """, member, tenant.id(), tenant.workspace(), role, actor, ASSIGNED_AT);
    }

    private static void scope(JdbcTemplate jdbc, TenantFixture tenant) {
        jdbc.queryForList("SELECT set_config('app.current_tenant_id',?,false), "
                + "set_config('app.current_workspace_id',?,false)", tenant.id().toString(), tenant.workspace().toString());
    }

    private static Connection runtimeConnection() throws SQLException {
        return DriverManager.getConnection(DATABASE.getJdbcUrl(), "nexa_runtime",
                CentralMigrationTestBootstrap.RUNTIME_PASSWORD);
    }

    private static JdbcTemplate jdbc(Connection connection) {
        return new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    }

    private record TenantFixture(UUID id, UUID workspace, UUID owner, UUID member, UUID identity, UUID memberIdentity,
                                 UUID customRole) {
        AuthorizationResolutionRequest request(UUID membership) {
            UUID user = membership.equals(owner) ? identity : memberIdentity;
            return new AuthorizationResolutionRequest(new MembershipId(membership.toString()), new UserId(user.toString()),
                    new TenantId(id.toString()), new WorkspaceId(workspace.toString()), "INTERNAL", Set.of(), 0);
        }
    }
}
