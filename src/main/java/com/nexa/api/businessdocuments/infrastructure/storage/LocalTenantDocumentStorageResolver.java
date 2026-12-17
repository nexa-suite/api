package com.nexa.api.businessdocuments.infrastructure.storage;

import com.nexa.api.businessdocuments.application.port.ObjectStoragePort;
import com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorage;
import com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorageResolver;
import com.nexa.api.shared.application.error.TechnicalFailureException;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/** Local operator registry for explicitly provisioned S3-compatible resources; never uses global storage. */
public final class LocalTenantDocumentStorageResolver implements TenantDocumentStorageResolver {
    private static final Set<String> KEYS = Set.of("tenant-id", "resource-id", "revision", "state", "endpoint",
            "bucket", "region", "access-key", "secret-key");
    private final Path registry;

    public LocalTenantDocumentStorageResolver(Path registry) {
        this.registry = Objects.requireNonNull(registry).toAbsolutePath().normalize();
    }

    @Override
    public TenantDocumentStorage bind(UUID tenantId, UUID workspaceId) {
        Objects.requireNonNull(tenantId, "Tenant scope is required");
        Objects.requireNonNull(workspaceId, "Workspace scope is required");
        Descriptor descriptor = read(tenantId);
        var environment = new StandardEnvironment();
        Map<String, Object> values = new HashMap<>();
        descriptor.values.forEach((key, value) -> values.put("nexa.object-storage." + key, value));
        values.put("nexa.object-storage.timeout-ms", "5000");
        environment.getPropertySources().addFirst(new MapPropertySource("tenant-storage", values));
        environment.setActiveProfiles("local", "minio");
        new ObjectStorageRuntimeConfigurationValidator(environment);
        return new BoundStorage(tenantId, workspaceId, descriptor, environment);
    }

    private Descriptor read(UUID tenantId) {
        try {
            requirePrivate(registry, true);
            Path file = registry.resolve(tenantId + ".properties");
            requirePrivate(file, false);
            if (Files.size(file) > 16384) throw unavailable();
            Properties properties = new Properties() {
                @Override public synchronized Object put(Object key, Object value) {
                    if (containsKey(key)) throw unavailable();
                    return super.put(key, value);
                }
            };
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) { properties.load(reader); }
            if (!properties.stringPropertyNames().equals(KEYS)) throw unavailable();
            Map<String, String> values = new HashMap<>();
            for (String key : KEYS) {
                String value = properties.getProperty(key);
                if (value == null || value.isBlank() || !value.equals(value.strip())
                        || value.chars().anyMatch(Character::isISOControl)) throw unavailable();
                values.put(key, value);
            }
            if (!tenantId.toString().equals(values.get("tenant-id")) || !"READY".equals(values.get("state"))
                    || !values.get("revision").matches("[1-9][0-9]{0,17}")
                    || !UUID.fromString(values.get("resource-id")).toString().equals(values.get("resource-id"))
                    || !values.get("bucket").matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) throw unavailable();
            var endpoint = java.net.URI.create(values.get("endpoint"));
            if (endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                    || endpoint.getRawUserInfo() != null || endpoint.getHost() == null
                    || !("https".equals(endpoint.getScheme()) || ("http".equals(endpoint.getScheme())
                    && Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(endpoint.getHost())))) throw unavailable();
            return new Descriptor(Map.copyOf(values));
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException failure) {
            throw unavailable();
        }
    }

    private static void requirePrivate(Path path, boolean directory) throws IOException {
        if (Files.isSymbolicLink(path) || (directory ? !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                : !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) throw unavailable();
        var permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (permissions.stream().anyMatch(permission -> permission.name().startsWith("GROUP_")
                || permission.name().startsWith("OTHERS_")) || !permissions.contains(PosixFilePermission.OWNER_READ)
                || (directory && !permissions.contains(PosixFilePermission.OWNER_EXECUTE))) throw unavailable();
        var processOwner = path.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        if (!Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).equals(processOwner)) throw unavailable();
        // Parent links or writable ancestors could redirect a supposedly private resource descriptor.
        Path parent = path.getParent();
        while (parent != null) {
            if (Files.isSymbolicLink(parent)) throw unavailable();
            parent = parent.getParent();
        }
    }

    private final class BoundStorage implements TenantDocumentStorage {
        private final UUID tenantId;
        private final Descriptor descriptor;
        private final StandardEnvironment environment;
        private ObjectStoragePort delegate;
        private final String documentPrefix;
        private final String evidencePrefix;

        private BoundStorage(UUID tenantId, UUID workspaceId, Descriptor descriptor, StandardEnvironment environment) {
            this.tenantId = tenantId;
            this.descriptor = descriptor;
            this.environment = environment;
            documentPrefix = "documents/" + tenantId + "/" + workspaceId + "/";
            evidencePrefix = "evidence/quarantine/" + tenantId + "/" + workspaceId + "/";
        }

        private synchronized ObjectStoragePort delegate() {
            if (delegate == null) delegate = new S3CompatibleObjectStorageAdapter(environment);
            return delegate;
        }

        @Override public void verifyReadyIO() { verifyResource(); }

        private void verifyResource() {
            if (!descriptor.equals(read(tenantId))) throw unavailable();
            String identity = tenantId + "\n" + descriptor.values.get("resource-id") + "\n";
            String marker = ".nexa-resource-identity/" + descriptor.values.get("resource-id");
            try (InputStream input = delegate().open(marker)) {
                if (!identity.equals(new String(input.readNBytes(128), StandardCharsets.UTF_8)) || input.read() != -1) throw unavailable();
            } catch (IOException | RuntimeException failure) { throw unavailable(); }
        }

        private void requireScope(String key) {
            if (key == null || key.contains("..") || key.contains("\\") || key.contains("%")
                    || !(key.startsWith(documentPrefix) || key.startsWith(evidencePrefix))) throw unavailable();
            String relative = key.substring(key.startsWith(documentPrefix) ? documentPrefix.length() : evidencePrefix.length());
            String uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
            if (!(key.startsWith(documentPrefix) ? relative.matches(uuid + "\\.[A-Za-z0-9]{1,12}")
                    : relative.matches(uuid + "/" + uuid + "\\.bin"))) throw unavailable();
            verifyResource();
        }

        @Override public String resourceName() {
            try {
                byte[] locator = (descriptor.values.get("endpoint") + "\n" + descriptor.values.get("bucket"))
                        .getBytes(StandardCharsets.UTF_8);
                String fingerprint = java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(locator));
                return "tenant-resource:" + descriptor.values.get("resource-id") + ":" + fingerprint;
            } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
        }
        @Override public StoredObject put(String key, InputStream input, long size, String type) {
            requireScope(key);
            return delegate().put(key, input, size, type);
        }
        @Override public InputStream open(String key) { requireScope(key); return delegate().open(key); }
        @Override public void delete(String key) { requireScope(key); delegate().delete(key); }
    }

    private record Descriptor(Map<String, String> values) {
        @Override public String toString() { return "Tenant storage descriptor[redacted]"; }
    }

    private static TechnicalFailureException unavailable() {
        return new TechnicalFailureException(TechnicalFailureException.Kind.TECHNICAL_CAPABILITY_UNAVAILABLE,
                "Verified Tenant object storage is unavailable");
    }
}
