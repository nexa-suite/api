package com.nexa.api.support;

import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseCredentials;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseReadinessVerifier;
import com.nexa.api.bootstrap.runtime.database.tenant.local.TenantBusinessDatabaseMigrationRequirements;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
class TenantDatabaseRestoreIT {
    private static final String RUNTIME = "nexa_runtime";

    @Test
    @Timeout(180)
    void restoresOneTenantSnapshotWithFreshCredentialsAndIntactScope() throws Exception {
        UUID tenant = UUID.randomUUID(), workspace = UUID.randomUUID();
        UUID otherTenant = UUID.randomUUID(), otherWorkspace = UUID.randomUUID();
        UUID category = UUID.randomUUID(), event = UUID.randomUUID();
        try (var source = new DisposableTenantDatabase(tenant, workspace);
             var other = new DisposableTenantDatabase(otherTenant, otherWorkspace)) {
            addCategory(source.admin(), tenant, workspace, category, "Recovery original");
            addCategory(other.admin(), otherTenant, otherWorkspace, UUID.randomUUID(), "Other tenant");
            source.admin().update("""
                    INSERT INTO integration.outbox_event
                        (event_id, event_type, aggregate_type, aggregate_id, tenant_id, workspace_id,
                         occurred_at, correlation_id, schema_version, payload, status, attempt_count)
                    VALUES (?, 'RecoveryProbe', 'Category', ?, ?, ?, CURRENT_TIMESTAMP,
                            'restore-fixture', '1', '{"probe":true}'::jsonb, 'PENDING', 1)
                    """, event, category, tenant, workspace);

            try (var restored = source.restoreSnapshot()) {
                source.admin().update("UPDATE catalog_management.category SET name=? WHERE id=?",
                        "Changed after snapshot", category);
                assertThat(readCategories(source.credentials(RUNTIME), tenant, workspace))
                        .containsExactly("Changed after snapshot");

                restored.flyway().validate();
                var installedVersions = Arrays.stream(restored.flyway().info().applied())
                        .filter(migration -> migration.getVersion() != null && migration.getState() == MigrationState.SUCCESS)
                        .map(migration -> migration.getVersion().getVersion()).collect(Collectors.toSet());
                TenantBusinessDatabaseMigrationRequirements.load().verifyRequiredMigrations(installedVersions);

                var login = restored.credentials(RUNTIME);
                var oldLogin = source.credentials(RUNTIME);
                assertThat(login.jdbcUrl()).isNotEqualTo(oldLogin.jdbcUrl());
                assertThatThrownBy(() -> {
                    try (var ignored = DriverManager.getConnection(login.jdbcUrl(), oldLogin.username(), oldLogin.password())) {
                        // If the old password authenticates, the assertion must fail.
                    }
                }).isInstanceOfSatisfying(SQLException.class, failure ->
                        assertThat(failure.getSQLState()).isEqualTo("28P01"));

                UUID identity = TenantBusinessIntegrationFixture.databaseIdentity(tenant);
                try (var connection = connect(login)) {
                    TenantBusinessDatabaseReadinessVerifier.verifyRuntimeRole(connection);
                    TenantBusinessDatabaseReadinessVerifier.verifyIdentityAndWorkspace(connection, tenant, workspace, identity);
                    assertThatThrownBy(() -> TenantBusinessDatabaseReadinessVerifier.verifyIdentityAndWorkspace(
                            connection, tenant, workspace, UUID.randomUUID()))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("identity");
                    assertThatThrownBy(() -> TenantBusinessDatabaseReadinessVerifier.verifyIdentityAndWorkspace(
                            connection, tenant, otherWorkspace, identity))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("scope anchor");
                }

                assertThat(readCategories(login, tenant, workspace)).containsExactly("Recovery original");
                assertThat(readCategories(login, null, null)).isEmpty();
                assertThat(readCategories(login, tenant, otherWorkspace)).isEmpty();
                assertThat(readCategories(login, otherTenant, otherWorkspace)).isEmpty();
                assertThat(readCategories(other.credentials(RUNTIME), otherTenant, otherWorkspace))
                        .containsExactly("Other tenant");
                assertThat(restored.admin().queryForObject("""
                        SELECT status || ':' || attempt_count || ':' || (payload->>'probe')
                        FROM integration.outbox_event WHERE event_id=? AND tenant_id=? AND workspace_id=?
                        """, String.class, event, tenant, workspace)).isEqualTo("PENDING:1:true");
            }
        }
    }

    private static void addCategory(JdbcTemplate jdbc, UUID tenant, UUID workspace, UUID id, String name) {
        jdbc.update("""
                INSERT INTO catalog_management.category
                    (id, tenant_id, workspace_id, slug, name, created_at, updated_at)
                VALUES (?, ?, ?, 'recovery-fixture', ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, id, tenant, workspace, name);
    }

    private static List<String> readCategories(TenantBusinessDatabaseCredentials login, UUID tenant, UUID workspace)
            throws SQLException {
        try (var connection = connect(login)) {
            connection.setAutoCommit(false);
            if (tenant != null && workspace != null) {
                try (var scope = connection.prepareStatement("""
                        SELECT set_config('app.current_tenant_id', ?, true),
                               set_config('app.current_workspace_id', ?, true)
                        """)) {
                    scope.setString(1, tenant.toString());
                    scope.setString(2, workspace.toString());
                    scope.execute();
                }
            }
            try (var query = connection.createStatement();
                 var rows = query.executeQuery("SELECT name FROM catalog_management.category ORDER BY name")) {
                var names = new java.util.ArrayList<String>();
                while (rows.next()) names.add(rows.getString(1));
                return List.copyOf(names);
            } finally {
                connection.rollback();
            }
        }
    }

    private static Connection connect(TenantBusinessDatabaseCredentials login) throws SQLException {
        return DriverManager.getConnection(login.jdbcUrl(), login.username(), login.password());
    }
}
