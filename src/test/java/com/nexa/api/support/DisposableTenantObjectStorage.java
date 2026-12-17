package com.nexa.api.support;

import com.nexa.api.businessdocuments.infrastructure.storage.LocalTenantDocumentStorageResolver;
import com.nexa.api.businessdocuments.infrastructure.storage.S3CompatibleObjectStorageAdapter;
import com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorage;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Owns only its newly created disposable provider; never connects to an existing service or global bucket. */
public final class DisposableTenantObjectStorage implements AutoCloseable {
    private final GenericContainer<?> container;
    private final Path registry;
    private final Map<UUID, Resource> resources = new HashMap<>();

    public DisposableTenantObjectStorage(Path privateDirectory) throws IOException {
        registry = privateDirectory.toRealPath();
        Files.setPosixFilePermissions(registry, PosixFilePermissions.fromString("rwx------"));
        String administrator = "fixture-" + compact();
        String password = compact() + compact();
        container = new GenericContainer<>("nexa/minio-community:RELEASE.2025-10-15T17-29-55Z")
                .withLabel("com.nexa.disposable-tenant-storage", "true")
                .withCreateContainerCmdModifier(command -> command.getHostConfig().withMemory(536870912L)
                        .withPortBindings(new com.github.dockerjava.api.model.PortBinding(
                                com.github.dockerjava.api.model.Ports.Binding.bindIpAndPort("127.0.0.1", 0),
                                new com.github.dockerjava.api.model.ExposedPort(9000))))
                .withEnv("MINIO_ROOT_USER", administrator).withEnv("MINIO_ROOT_PASSWORD", password)
                .withExposedPorts(9000).withCommand("server", "/data", "--address", ":9000")
                .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000)
                        .withStartupTimeout(Duration.ofSeconds(60)));
        try {
            container.start();
            mc("alias", "set", "fixture", "http://127.0.0.1:9000", administrator, password);
        } catch (RuntimeException failure) {
            container.close();
            throw new IllegalStateException("Disposable object-storage fixture could not start");
        }
    }

    public synchronized TenantDocumentStorage provision(UUID tenantId, UUID workspaceId) {
        if (!resources.containsKey(tenantId)) {
            String suffix = compact();
            Resource resource = new Resource(UUID.randomUUID(), "tenant-" + suffix, "tenant-" + compact(), compact() + compact());
            Path descriptor = registry.resolve(tenantId + ".properties");
            if (Files.exists(descriptor)) throw new IllegalStateException("Fixture refuses to replace an existing storage descriptor");
            try {
                mc("mb", "fixture/" + resource.bucket);
                mc("admin", "user", "add", "fixture", resource.user, resource.password);
                String policy = """
                        {"Version":"2012-10-17","Statement":[
                        {"Effect":"Allow","Action":["s3:GetObject","s3:PutObject","s3:DeleteObject"],
                         "Resource":["arn:aws:s3:::%s/documents/*","arn:aws:s3:::%s/evidence/quarantine/*"]},
                        {"Effect":"Allow","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/.nexa-resource-identity/*"},
                        {"Effect":"Deny","Action":["s3:PutObject","s3:DeleteObject"],"Resource":"arn:aws:s3:::%s/.nexa-resource-identity/*"}]}
                        """.formatted(resource.bucket, resource.bucket, resource.bucket, resource.bucket);
                String policyFile = "/tmp/" + resource.bucket + ".json";
                writePrivateContainerFile(policyFile, policy);
                mc("admin", "policy", "create", "fixture", resource.bucket, policyFile);
                mc("admin", "policy", "attach", "fixture", resource.bucket, "--user", resource.user);
                String marker = "/tmp/" + resource.id + ".identity";
                writePrivateContainerFile(marker, tenantId + "\n" + resource.id + "\n");
                mc("cp", marker, "fixture/" + resource.bucket + "/.nexa-resource-identity/" + resource.id);
                String properties = "tenant-id=" + tenantId + "\nresource-id=" + resource.id
                        + "\nrevision=1\nstate=READY\nendpoint=" + endpoint() + "\nbucket=" + resource.bucket
                        + "\nregion=us-east-1\naccess-key=" + resource.user + "\nsecret-key=" + resource.password + "\n";
                Files.createFile(descriptor, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                Files.writeString(descriptor, properties);
                var bound = new LocalTenantDocumentStorageResolver(registry).bind(tenantId, workspaceId);
                bound.verifyReadyIO();
                resources.put(tenantId, resource);
                return bound;
            } catch (Exception failure) {
                try { Files.deleteIfExists(descriptor); } catch (IOException ignored) { }
                throw new IllegalStateException("Disposable Tenant storage provisioning failed; discard this fixture");
            }
        }
        return new LocalTenantDocumentStorageResolver(registry).bind(tenantId, workspaceId);
    }

    public synchronized TenantDocumentStorage bind(UUID tenantId, UUID workspaceId) {
        if (!resources.containsKey(tenantId)) throw new IllegalStateException("No explicitly provisioned fixture resource exists");
        return new LocalTenantDocumentStorageResolver(registry).bind(tenantId, workspaceId);
    }

    public S3CompatibleObjectStorageAdapter credentialTryingOtherBucket(UUID credentialTenant, UUID resourceTenant) {
        Resource credentials = resources.get(credentialTenant);
        Resource resource = resources.get(resourceTenant);
        if (credentials == null || resource == null) throw new IllegalStateException("Fixture Tenant resource is missing");
        return new S3CompatibleObjectStorageAdapter(new MockEnvironment()
                .withProperty("nexa.object-storage.endpoint", endpoint()).withProperty("nexa.object-storage.bucket", resource.bucket)
                .withProperty("nexa.object-storage.region", "us-east-1").withProperty("nexa.object-storage.access-key", credentials.user)
                .withProperty("nexa.object-storage.secret-key", credentials.password));
    }

    public Path registry() { return registry; }
    private String endpoint() { return "http://" + container.getHost() + ":" + container.getMappedPort(9000); }
    private static String compact() { return UUID.randomUUID().toString().replace("-", ""); }
    private void writePrivateContainerFile(String path, String content) throws IOException, InterruptedException {
        // Write as the MinIO user so mode 0600 remains readable by mc.
        var result = container.execInContainer("sh", "-ec", """
                umask 077
                set -C
                printf '%s' "$2" > "$1"
                """, "nexa-fixture", path, content);
        if (result.getExitCode() != 0) throw new IOException("Could not write private fixture file");
    }

    private void mc(String... arguments) {
        String[] command = new String[arguments.length + 1];
        command[0] = "mc";
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        try {
            if (container.execInContainer(command).getExitCode() != 0) throw new IllegalStateException("Fixture provider setup rejected");
        } catch (Exception failure) { throw new IllegalStateException("Disposable storage setup failed"); }
    }

    @Override public void close() {
        container.close();
        for (UUID tenant : resources.keySet()) {
            try { Files.deleteIfExists(registry.resolve(tenant + ".properties")); } catch (IOException ignored) { }
        }
    }
    private record Resource(UUID id, String bucket, String user, String password) {
        @Override public String toString() { return "Disposable Tenant resource[redacted]"; }
    }
}
