package com.nexa.api.businessdocuments.infrastructure.storage;

import com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorageResolver;
import com.nexa.api.shared.application.error.TechnicalFailureException;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.nio.file.Path;

/** Tenant storage never inherits the singleton legacy root, bucket or credentials. */
@Configuration(proxyBeanMethods = false)
@Profile("!test")
public class TenantDocumentStorageConfiguration {
    @Bean
    TenantDocumentStorageResolver tenantDocumentStorageResolver(
            Environment environment,
            @Value("${nexa.tenant-business.object-storage.registry-directory:}") String directory) {
        if (environment.acceptsProfiles(Profiles.of("local"))
                && directory != null && !directory.isBlank() && Path.of(directory).isAbsolute()) {
            return new LocalTenantDocumentStorageResolver(Path.of(directory));
        }
        return (tenantId, workspaceId) -> {
            throw new TechnicalFailureException(
                    TechnicalFailureException.Kind.TECHNICAL_CAPABILITY_UNAVAILABLE,
                    "Tenant object storage requires an explicitly provisioned resource binding");
        };
    }
}
