package com.nexa.api.support;

import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseCredentials;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Physically independent disposable Tenant PostgreSQL with a distinct password for every dedicated login. */
final class DisposableTenantDatabase implements AutoCloseable {
    private static final String DATABASE = "nexa_tenant_business";
    private static final String ARCHIVE = "/tmp/nexa-tenant-recovery.dump";
    private static final List<String> ROLES = List.of("nexa_runtime", "nexa_policy_snapshot_writer",
            "nexa_wallet_recharge_worker", "nexa_business_documents_worker", "nexa_payments_worker",
            "nexa_business_traceability_worker", "nexa_warehouse_reservation_expiry_worker",
            "nexa_driver_coordinate_retention_worker");
    private final PostgreSQLContainer container;
    private final Map<String, TenantBusinessDatabaseCredentials> credentials = new HashMap<>();
    private final JdbcTemplate admin;
    private final Flyway flyway;

    DisposableTenantDatabase(UUID tenant, UUID workspace) {
        this();
        try {
            flyway.migrate();
            admin.update("insert into nexa_platform.tenant_business_database_identity(singleton,tenant_id,database_identity) values(true,?,?)",
                    tenant, TenantBusinessIntegrationFixture.databaseIdentity(tenant));
            admin.update("insert into nexa_platform.tenant_workspace_scope_anchor(tenant_id,workspace_id) values(?,?)", tenant, workspace);
        } catch (RuntimeException failure) {
            close();
            throw new IllegalStateException("Disposable Tenant PostgreSQL migration failed", failure);
        }
    }

    private DisposableTenantDatabase() {
        container = new PostgreSQLContainer("postgres:18.4-alpine").withDatabaseName(DATABASE)
                .withUsername("nexa_tenant_bootstrap_admin").withPassword(randomSecret())
                .withLabel("com.nexa.disposable-tenant-database", "true")
                .withCreateContainerCmdModifier(command -> command.getHostConfig().withMemory(268435456L)
                        .withPortBindings(new com.github.dockerjava.api.model.PortBinding(
                                com.github.dockerjava.api.model.Ports.Binding.bindIpAndPort("127.0.0.1", 0),
                                new com.github.dockerjava.api.model.ExposedPort(5432))));
        try {
            container.start();
            admin = new JdbcTemplate(new DriverManagerDataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword()));
            admin.execute("REVOKE CONNECT,TEMPORARY ON DATABASE nexa_tenant_business FROM PUBLIC");
            admin.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            String migratorPassword = randomSecret();
            admin.execute("CREATE ROLE nexa_migrator LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD '" + migratorPassword + "'");
            admin.execute("GRANT CONNECT,CREATE ON DATABASE nexa_tenant_business TO nexa_migrator");
            admin.execute("GRANT USAGE,CREATE ON SCHEMA public TO nexa_migrator");
            for (String role : ROLES) {
                String password = randomSecret();
                admin.execute("CREATE ROLE " + role + " LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD '" + password + "'");
                admin.execute("GRANT CONNECT ON DATABASE nexa_tenant_business TO " + role);
                credentials.put(role, new TenantBusinessDatabaseCredentials(container.getJdbcUrl(), role, password));
            }
            flyway = Flyway.configure().dataSource(container.getJdbcUrl(), "nexa_migrator", migratorPassword)
                    .locations("classpath:db/tenant-migration").load();
        } catch (RuntimeException failure) {
            container.close();
            throw new IllegalStateException("Disposable Tenant PostgreSQL provisioning failed");
        }
    }

    DisposableTenantDatabase restoreSnapshot() throws IOException, InterruptedException {
        // Only this fixture can supply the source archive or create the destination.
        if (container.execInContainer("sh", "-ec",
                "umask 077; exec pg_dump --no-password --format=custom --file=\"$1\" --username=\"$2\" --dbname=\"$3\"",
                "nexa-dump", ARCHIVE, container.getUsername(), DATABASE).getExitCode() != 0) {
            throw new IllegalStateException("Disposable Tenant pg_dump failed");
        }
        byte[] snapshot = container.copyFileFromContainer(ARCHIVE, input -> input.readNBytes(8 * 1024 * 1024 + 1));
        if (snapshot.length == 0 || snapshot.length > 8 * 1024 * 1024) {
            throw new IllegalStateException("Disposable Tenant archive is outside the fixture size limit");
        }
        var restored = new DisposableTenantDatabase();
        try {
            restored.container.copyFileToContainer(Transferable.of(snapshot, 0600), ARCHIVE);
            if (restored.container.execInContainer("pg_restore", "--no-password", "--exit-on-error",
                    "--single-transaction", "--username=" + restored.container.getUsername(),
                    "--dbname=" + DATABASE, ARCHIVE).getExitCode() != 0) {
                throw new IllegalStateException("Disposable Tenant pg_restore failed");
            }
            return restored;
        } catch (IOException | InterruptedException | RuntimeException failure) {
            restored.close();
            throw failure;
        }
    }

    JdbcTemplate admin() { return admin; }
    Flyway flyway() { return flyway; }
    TenantBusinessDatabaseCredentials credentials(String role) {
        var value = credentials.get(role);
        if (value == null) throw new IllegalStateException("Dedicated fixture role is not provisioned");
        return value;
    }
    private static String randomSecret() { return UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""); }
    @Override public void close() { container.close(); }
}
