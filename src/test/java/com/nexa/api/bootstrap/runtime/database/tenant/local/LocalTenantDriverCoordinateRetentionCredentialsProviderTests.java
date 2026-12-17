package com.nexa.api.bootstrap.runtime.database.tenant.local;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalTenantDriverCoordinateRetentionCredentialsProviderTests {
    @TempDir Path root;

    @Test
    void resolvesOnlyPrivateTenantBoundDedicatedCredential() throws Exception {
        UUID tenant = UUID.randomUUID();
        String reference = reference(tenant);
        write(tenant, reference, "nexa_driver_coordinate_retention_worker");
        var credentials = new LocalTenantDriverCoordinateRetentionCredentialsProvider(root).requireCredentials(reference);
        assertThat(credentials.username()).isEqualTo("nexa_driver_coordinate_retention_worker");
        assertThat(credentials.jdbcUrl()).contains("tenant-db-" + tenant);
        assertThatThrownBy(() -> new LocalTenantDriverCoordinateRetentionCredentialsProvider(root)
                .requireCredentials(reference(UUID.randomUUID()))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsRuntimeRoleAndReboundReference() throws Exception {
        UUID tenant = UUID.randomUUID();
        write(tenant, reference(tenant), "nexa_runtime");
        var provider = new LocalTenantDriverCoordinateRetentionCredentialsProvider(root);
        assertThatThrownBy(() -> provider.requireCredentials(reference(tenant))).isInstanceOf(IllegalStateException.class);
        write(tenant, reference(UUID.randomUUID()), "nexa_driver_coordinate_retention_worker");
        assertThatThrownBy(() -> provider.requireCredentials(reference(tenant))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsNonPrivateCredentialFile() throws Exception {
        UUID tenant = UUID.randomUUID();
        Path file = write(tenant, reference(tenant), "nexa_driver_coordinate_retention_worker");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThatThrownBy(() -> new LocalTenantDriverCoordinateRetentionCredentialsProvider(root)
                .requireCredentials(reference(tenant))).isInstanceOf(IllegalStateException.class);
    }

    private Path write(UUID tenant, String reference, String role) throws Exception {
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        Path directory = root.resolve(tenant.toString());
        Files.createDirectories(directory);
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Path file = directory.resolve("driver-coordinate-retention-worker.properties");
        Files.writeString(file, "credential-secret-reference=" + reference
                + "\njdbc-url=jdbc:postgresql://127.0.0.1:5432/nexa_tenant_business"
                + "\napi-jdbc-url=jdbc:postgresql://tenant-db-" + tenant + ":5432/nexa_tenant_business"
                + "\nusername=" + role + "\npassword=test-only-retention-credential\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return file;
    }

    private static String reference(UUID tenant) { return "local-tenant-driver-coordinate-retention-worker:" + tenant; }
}
