package com.nexa.api.businessdocuments.infrastructure.storage;

import com.nexa.api.shared.application.error.TechnicalFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

class LocalTenantDocumentStorageResolverTests {
    @TempDir Path registry;
    private final UUID tenant = UUID.randomUUID();
    private final UUID workspace = UUID.randomUUID();
    private final UUID resource = UUID.randomUUID();

    @Test
    void bindsOnlyItsExactScopeAndPinsResourceLocatorInMetadata() throws Exception {
        write("READY", 1);
        try (var construction = mockConstruction(S3CompatibleObjectStorageAdapter.class, (mock, ignored) ->
                when(mock.open(anyString())).thenAnswer(call -> marker()))) {
            var resolver = new LocalTenantDocumentStorageResolver(registry.toRealPath());
            var bound = resolver.bind(tenant, workspace);
            assertThat(bound.resourceName()).startsWith("tenant-resource:" + resource + ":").hasSize(117);
            String key = "documents/" + tenant + "/" + workspace + "/" + UUID.randomUUID() + ".pdf";
            bound.open(key).close();
            assertThatThrownBy(() -> bound.open(key.replace(tenant.toString(), UUID.randomUUID().toString())))
                    .isInstanceOf(TechnicalFailureException.class);
            assertThatThrownBy(() -> bound.delete(key.replace(workspace.toString(), UUID.randomUUID().toString())))
                    .isInstanceOf(TechnicalFailureException.class);
            assertThatThrownBy(() -> bound.open(".nexa-resource-identity/" + resource)).isInstanceOf(TechnicalFailureException.class);
            assertThatThrownBy(() -> resolver.bind(UUID.randomUUID(), workspace)).isInstanceOf(TechnicalFailureException.class);
            assertThat(construction.constructed()).hasSize(1);
        }
    }

    @Test
    void capturedBindingRejectsSuspensionAndRevisionChanges() throws Exception {
        write("READY", 1);
        try (var ignored = mockConstruction(S3CompatibleObjectStorageAdapter.class, (mock, context) ->
                when(mock.open(anyString())).thenAnswer(call -> marker()))) {
            var bound = new LocalTenantDocumentStorageResolver(registry.toRealPath()).bind(tenant, workspace);
            String key = "documents/" + tenant + "/" + workspace + "/" + UUID.randomUUID() + ".pdf";
            write("SUSPENDED", 1);
            assertThatThrownBy(() -> bound.open(key)).isInstanceOf(TechnicalFailureException.class);
            write("READY", 2);
            assertThatThrownBy(() -> bound.delete(key)).isInstanceOf(TechnicalFailureException.class);
        }
    }

    @Test
    void physicalIdentityMismatchFailsClosed() throws Exception {
        write("READY", 1);
        try (var ignored = mockConstruction(S3CompatibleObjectStorageAdapter.class, (mock, context) ->
                when(mock.open(anyString())).thenAnswer(call -> new ByteArrayInputStream("wrong identity".getBytes(StandardCharsets.UTF_8))))) {
            assertThatThrownBy(() -> new LocalTenantDocumentStorageResolver(registry.toRealPath()).bind(tenant, workspace).verifyReadyIO())
                    .isInstanceOf(TechnicalFailureException.class);
        }
    }

    @Test
    void rejectsDuplicateKeysAndNonPrivateFilesBeforeConnecting() throws Exception {
        Path file = write("READY", 1);
        Files.writeString(file, Files.readString(file) + "bucket=another-bucket\n");
        assertThatThrownBy(() -> new LocalTenantDocumentStorageResolver(registry.toRealPath()).bind(tenant, workspace))
                .isInstanceOf(TechnicalFailureException.class);
        write("READY", 1);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThatThrownBy(() -> new LocalTenantDocumentStorageResolver(registry.toRealPath()).bind(tenant, workspace))
                .isInstanceOf(TechnicalFailureException.class);
    }

    @Test
    void rejectsSymlinkAndInsecureRemoteEndpoint() throws Exception {
        Path file = write("READY", 1);
        Path target = registry.resolve("target");
        Files.move(file, target);
        Files.createSymbolicLink(file, target);
        assertThatThrownBy(() -> new LocalTenantDocumentStorageResolver(registry.toRealPath()).bind(tenant, workspace))
                .isInstanceOf(TechnicalFailureException.class);
        Files.delete(file);
        write("READY", 1);
        Files.writeString(file, Files.readString(file).replace("http://127.0.0.1:1", "http://remote.example.test:9000"));
        assertThatThrownBy(() -> new LocalTenantDocumentStorageResolver(registry.toRealPath()).bind(tenant, workspace))
                .isInstanceOf(TechnicalFailureException.class);
    }

    @Test
    void ownershipValidationDoesNotRequireAnExistingHomeDirectory() throws Exception {
        write("READY", 1);
        String previousHome = System.getProperty("user.home");
        try (var ignored = mockConstruction(S3CompatibleObjectStorageAdapter.class, (mock, context) ->
                when(mock.open(anyString())).thenAnswer(call -> marker()))) {
            System.setProperty("user.home", registry.resolve("no-home-directory").toString());
            assertThat(new LocalTenantDocumentStorageResolver(registry.toRealPath()).bind(tenant, workspace)).isNotNull();
        } finally {
            System.setProperty("user.home", previousHome);
        }
    }

    @Test
    void metadataBindingDoesNotRequireProviderAvailabilityButIoStillFailsClosed() throws Exception {
        write("READY", 1);
        try (var construction = mockConstruction(S3CompatibleObjectStorageAdapter.class, (mock, context) ->
                when(mock.open(anyString())).thenThrow(new IllegalStateException("provider unavailable")))) {
            var bound = new LocalTenantDocumentStorageResolver(registry.toRealPath()).bind(tenant, workspace);
            assertThat(construction.constructed()).isEmpty();
            assertThatThrownBy(bound::verifyReadyIO).isInstanceOf(TechnicalFailureException.class);
            assertThatThrownBy(() -> bound.open("documents/" + tenant + "/" + workspace + "/" + UUID.randomUUID() + ".pdf"))
                    .isInstanceOf(TechnicalFailureException.class);
        }
    }

    @Test
    void escapedControlCharactersAreRejectedBeforeProviderDispatch() throws Exception {
        Path file = write("READY", 1);
        Files.writeString(file, Files.readString(file).replace("access-key=test-only-user", "access-key=test\\nonly-user"));
        try (var construction = mockConstruction(S3CompatibleObjectStorageAdapter.class)) {
            assertThatThrownBy(() -> new LocalTenantDocumentStorageResolver(registry.toRealPath()).bind(tenant, workspace))
                    .isInstanceOf(TechnicalFailureException.class);
            assertThat(construction.constructed()).isEmpty();
        }
    }

    @Test
    void metadataAllocatesNoProviderAdapterAndEachBindingReusesOnlyItsOwnIoAdapter() throws Exception {
        write("READY", 1);
        try (var construction = mockConstruction(S3CompatibleObjectStorageAdapter.class, (mock, context) ->
                when(mock.open(anyString())).thenAnswer(call -> marker()))) {
            var resolver = new LocalTenantDocumentStorageResolver(registry.toRealPath());
            var first = resolver.bind(tenant, workspace);
            first.resourceName();
            assertThat(construction.constructed()).isEmpty();
            String key = "documents/" + tenant + "/" + workspace + "/" + UUID.randomUUID() + ".pdf";
            first.verifyReadyIO();
            try (var ignored = first.open(key)) { }
            first.delete(key);
            assertThat(construction.constructed()).hasSize(1);
            org.mockito.Mockito.verify(construction.constructed().getFirst(), org.mockito.Mockito.times(3))
                    .open(".nexa-resource-identity/" + resource);
            var second = resolver.bind(tenant, workspace);
            second.resourceName();
            assertThat(construction.constructed()).hasSize(1);
            second.verifyReadyIO();
            assertThat(construction.constructed()).hasSize(2);
        }
    }

    private ByteArrayInputStream marker() {
        return new ByteArrayInputStream((tenant + "\n" + resource + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private Path write(String state, int revision) throws Exception {
        Files.setPosixFilePermissions(registry, PosixFilePermissions.fromString("rwx------"));
        Path file = registry.resolve(tenant + ".properties");
        Files.writeString(file, "tenant-id=" + tenant + "\nresource-id=" + resource + "\nrevision=" + revision
                + "\nstate=" + state + "\nendpoint=http://127.0.0.1:1\nbucket=tenant-test-bucket"
                + "\nregion=us-east-1\naccess-key=test-only-user\nsecret-key=test-only-secret\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return file;
    }
}
