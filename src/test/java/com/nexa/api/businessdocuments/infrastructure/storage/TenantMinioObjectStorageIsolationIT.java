package com.nexa.api.businessdocuments.infrastructure.storage;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Disposable provider-policy checks; these do not attest a deployed S3 account. */
@Testcontainers
@EnabledIfSystemProperty(named = "nexa.tenant-storage.integration.enabled", matches = "true")
class TenantMinioObjectStorageIsolationIT {
    private static final String ROOT_USER = "tenant-storage-fixture-admin";
    private static final String ROOT_PASSWORD = UUID.randomUUID().toString();
    private static final String BUCKET_A = "tenant-storage-a";
    private static final String BUCKET_B = "tenant-storage-b";
    private static final String USER_A = "tenant-storage-user-a";
    private static final String USER_B = "tenant-storage-user-b";
    private static final String PASSWORD_A = UUID.randomUUID().toString();
    private static final String PASSWORD_B = UUID.randomUUID().toString();

    @TempDir Path registry;

    @Container
    private static final GenericContainer<?> MINIO = new GenericContainer<>(
            "nexa/minio-community:RELEASE.2025-10-15T17-29-55Z")
            .withEnv("MINIO_ROOT_USER", ROOT_USER)
            .withEnv("MINIO_ROOT_PASSWORD", ROOT_PASSWORD)
            .withExposedPorts(9000)
            .withCommand("server", "/data", "--address", ":9000")
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000)
                    .withStartupTimeout(Duration.ofSeconds(60)));

    @BeforeAll
    static void provisionIsolatedBuckets() throws Exception {
        mc("alias", "set", "fixture", "http://127.0.0.1:9000", ROOT_USER, ROOT_PASSWORD);
        provision(BUCKET_A, USER_A, PASSWORD_A);
        provision(BUCKET_B, USER_B, PASSWORD_B);
    }

    @Test
    void providerRejectsCrossTenantReadsWritesAndDeletesEvenWithoutApplicationGuard() throws Exception {
        var a = adapter(BUCKET_A, USER_A, PASSWORD_A);
        var b = adapter(BUCKET_B, USER_B, PASSWORD_B);
        String key = "documents/" + UUID.randomUUID() + "/" + UUID.randomUUID() + "/test.pdf";
        byte[] contentA = "tenant A private content".getBytes(StandardCharsets.UTF_8);
        byte[] contentB = "tenant B private content".getBytes(StandardCharsets.UTF_8);
        a.put(key, contentA, "application/pdf");
        b.put(key, contentB, "application/pdf");
        try {
            assertContent(a, key, contentA);
            assertContent(b, key, contentB);
            var aTryingB = adapter(BUCKET_B, USER_A, PASSWORD_A);
            var bTryingA = adapter(BUCKET_A, USER_B, PASSWORD_B);
            for (var intruder : new S3CompatibleObjectStorageAdapter[]{aTryingB, bTryingA}) {
                assertThatThrownBy(() -> intruder.open(key)).hasMessageContaining("HTTP 403");
                assertThatThrownBy(() -> intruder.put(key, contentA, "application/pdf"))
                        .hasMessageContaining("HTTP 403");
                assertThatThrownBy(() -> intruder.delete(key)).hasMessageContaining("HTTP 403");
            }
            assertContent(a, key, contentA);
            assertContent(b, key, contentB);
        } finally {
            a.delete(key);
            b.delete(key);
        }
    }

    @Test
    void resourceIdentityIsReadableButCannotBeModifiedByRuntimeCredentials() throws Exception {
        String marker = ".nexa-resource-identity/" + UUID.randomUUID();
        var administrator = adapter(BUCKET_A, ROOT_USER, ROOT_PASSWORD);
        var runtime = adapter(BUCKET_A, USER_A, PASSWORD_A);
        byte[] identity = "fixture resource identity".getBytes(StandardCharsets.UTF_8);
        administrator.put(marker, identity, "text/plain");
        try {
            assertContent(runtime, marker, identity);
            assertThatThrownBy(() -> runtime.put(marker, identity, "text/plain"))
                    .hasMessageContaining("HTTP 403");
            assertThatThrownBy(() -> runtime.delete(marker)).hasMessageContaining("HTTP 403");
            assertThatThrownBy(() -> runtime.put("outside-documents/private.bin", identity, "application/octet-stream"))
                    .hasMessageContaining("HTTP 403");
            assertContent(runtime, marker, identity);
        } finally {
            administrator.delete(marker);
        }
    }

    @Test
    void registeredTenantResourcesRoundTripAndRejectWrongScopeSuspensionAndResourceMismatch() throws Exception {
        UUID tenantA = UUID.randomUUID(), tenantB = UUID.randomUUID(), workspace = UUID.randomUUID();
        UUID resourceA = UUID.randomUUID(), resourceB = UUID.randomUUID();
        register(tenantA, resourceA, BUCKET_A, USER_A, PASSWORD_A);
        register(tenantB, resourceB, BUCKET_B, USER_B, PASSWORD_B);
        var administratorA = adapter(BUCKET_A, ROOT_USER, ROOT_PASSWORD);
        var administratorB = adapter(BUCKET_B, ROOT_USER, ROOT_PASSWORD);
        String markerA = ".nexa-resource-identity/" + resourceA;
        String markerB = ".nexa-resource-identity/" + resourceB;
        administratorA.put(markerA, (tenantA + "\n" + resourceA + "\n").getBytes(StandardCharsets.UTF_8), "text/plain");
        administratorB.put(markerB, (tenantB + "\n" + resourceB + "\n").getBytes(StandardCharsets.UTF_8), "text/plain");
        var resolver = new LocalTenantDocumentStorageResolver(registry.toRealPath());
        var a = resolver.bind(tenantA, workspace);
        var b = resolver.bind(tenantB, workspace);
        String keyA = "documents/" + tenantA + "/" + workspace + "/" + UUID.randomUUID() + ".pdf";
        String keyB = "documents/" + tenantB + "/" + workspace + "/" + UUID.randomUUID() + ".pdf";
        byte[] bytes = "scoped fixture".getBytes(StandardCharsets.UTF_8);
        try {
            assertThat(a.resourceName()).startsWith("tenant-resource:" + resourceA + ":").hasSize(117);
            a.put(keyA, bytes, "application/pdf");
            b.put(keyB, bytes, "application/pdf");
            try (var stream = a.open(keyA)) { assertThat(stream.readAllBytes()).containsExactly(bytes); }
            assertThatThrownBy(() -> a.open(keyB)).hasMessageContaining("unavailable");
            assertThatThrownBy(() -> a.put(keyB, bytes, "application/pdf")).hasMessageContaining("unavailable");
            assertThatThrownBy(() -> b.delete(keyA)).hasMessageContaining("unavailable");
            assertThatThrownBy(() -> resolver.bind(UUID.randomUUID(), workspace)).hasMessageContaining("unavailable");
            String wrongWorkspace = "documents/" + tenantA + "/" + UUID.randomUUID() + "/" + UUID.randomUUID() + ".pdf";
            assertThatThrownBy(() -> a.open(wrongWorkspace)).hasMessageContaining("unavailable");

            Path descriptor = registry.resolve(tenantA + ".properties");
            String original = Files.readString(descriptor);
            Files.writeString(descriptor, original.replace("state=READY", "state=SUSPENDED"));
            assertThatThrownBy(() -> a.open(keyA)).hasMessageContaining("unavailable");
            assertThatThrownBy(() -> resolver.bind(tenantA, workspace)).hasMessageContaining("unavailable");
            Files.writeString(descriptor, original.replace("revision=1", "revision=2"));
            assertThatThrownBy(() -> a.delete(keyA)).hasMessageContaining("unavailable");
            Files.writeString(descriptor, original);
            administratorA.put(markerA, (tenantB + "\n" + resourceA + "\n").getBytes(StandardCharsets.UTF_8), "text/plain");
            assertThatThrownBy(() -> resolver.bind(tenantA, workspace).verifyReadyIO()).hasMessageContaining("unavailable");
            // A rejected operation never deleted the other Tenant's object.
            try (var stream = b.open(keyB)) { assertThat(stream.readAllBytes()).containsExactly(bytes); }
        } finally {
            administratorA.delete(keyA);
            administratorB.delete(keyB);
            administratorA.delete(markerA);
            administratorB.delete(markerB);
        }
    }

    private void register(UUID tenant, UUID resource, String bucket, String user, String password) throws Exception {
        Files.setPosixFilePermissions(registry, PosixFilePermissions.fromString("rwx------"));
        Path descriptor = registry.resolve(tenant + ".properties");
        Files.writeString(descriptor, "tenant-id=" + tenant + "\nresource-id=" + resource
                + "\nrevision=1\nstate=READY\nendpoint=http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000)
                + "\nbucket=" + bucket + "\nregion=us-east-1\naccess-key=" + user + "\nsecret-key=" + password + "\n");
        Files.setPosixFilePermissions(descriptor, PosixFilePermissions.fromString("rw-------"));
    }

    private static void assertContent(S3CompatibleObjectStorageAdapter storage, String key, byte[] content)
            throws Exception {
        try (var stream = storage.open(key)) {
            assertThat(stream.readAllBytes()).containsExactly(content);
        }
    }

    private static S3CompatibleObjectStorageAdapter adapter(String bucket, String user, String password) {
        return new S3CompatibleObjectStorageAdapter(new MockEnvironment()
                .withProperty("nexa.object-storage.endpoint", "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000))
                .withProperty("nexa.object-storage.bucket", bucket)
                .withProperty("nexa.object-storage.access-key", user)
                .withProperty("nexa.object-storage.secret-key", password)
                .withProperty("nexa.object-storage.region", "us-east-1")
                .withProperty("nexa.object-storage.timeout-ms", "3000"));
    }

    private static void provision(String bucket, String user, String password) throws Exception {
        mc("mb", "fixture/" + bucket);
        mc("admin", "user", "add", "fixture", user, password);
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["s3:GetObject","s3:PutObject","s3:DeleteObject"],
                   "Resource":["arn:aws:s3:::%s/documents/*","arn:aws:s3:::%s/evidence/quarantine/*"]},
                  {"Effect":"Allow","Action":"s3:GetObject",
                   "Resource":"arn:aws:s3:::%s/.nexa-resource-identity/*"},
                  {"Effect":"Deny","Action":["s3:PutObject","s3:DeleteObject"],
                   "Resource":"arn:aws:s3:::%s/.nexa-resource-identity/*"}
                ]}
                """.formatted(bucket, bucket, bucket, bucket);
        String file = "/tmp/" + bucket + ".json";
        // Write as the rootless provider user so the private policy is readable by mc.
        var created = MINIO.execInContainer("sh", "-ec", "umask 077; printf '%s' \"$1\" > \"$2\"",
                "sh", policy, file);
        assertThat(created.getExitCode()).as("Disposable storage policy creation").isZero();
        mc("admin", "policy", "create", "fixture", bucket, file);
        mc("admin", "policy", "attach", "fixture", bucket, "--user", user);
    }

    private static void mc(String... arguments) throws Exception {
        String[] command = new String[arguments.length + 1];
        command[0] = "mc";
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        var result = MINIO.execInContainer(command);
        // Never include command arguments or provider output: they can contain credentials.
        assertThat(result.getExitCode()).as("Disposable storage fixture setup").isZero();
    }
}
