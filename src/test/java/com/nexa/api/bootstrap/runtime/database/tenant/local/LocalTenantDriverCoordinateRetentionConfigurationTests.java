package com.nexa.api.bootstrap.runtime.database.tenant.local;

import com.nexa.api.bootstrap.runtime.boundaries.TenantDriverCoordinateRetentionScheduler;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseBindingRegistry;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery;
import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorker;
import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorkerFactory;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.OrganizationDocumentSourceQuery;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;

class LocalTenantDriverCoordinateRetentionConfigurationTests {
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7})
    void fulfillmentHasExactlyOneReadyScopeReaderAcrossWorkerCombinations(int workers) {
        // No live central connection or private credentials are opened by this composition test.
        try (var ignored = mockConstruction(HikariDataSource.class)) {
            new ApplicationContextRunner()
                    .withInitializer(context -> context.getEnvironment().setActiveProfiles("local"))
                    .withUserConfiguration(LocalTenantDriverCoordinateRetentionConfiguration.class,
                            LocalTenantBusinessDocumentWorkerConfiguration.class,
                            LocalTenantBusinessTraceabilityWorkerConfiguration.class,
                            LocalTenantInventoryReservationExpiryWorkerConfiguration.class,
                            TenantDriverCoordinateRetentionScheduler.class)
                    .withBean(TenantBusinessDatabaseBindingRegistry.class, () -> mock(TenantBusinessDatabaseBindingRegistry.class))
                    .withBean(DriverCoordinateRetentionWorkerFactory.class, () -> mock(DriverCoordinateRetentionWorkerFactory.class))
                    .withBean(OrganizationDocumentSourceQuery.class, () -> mock(OrganizationDocumentSourceQuery.class))
                    .withPropertyValues("spring.datasource.url=jdbc:postgresql://127.0.0.1:1/test",
                            "NEXA_BUSINESS_DOCUMENTS_SCOPE_READER_PASSWORD=test-only-scope-reader",
                            "nexa.tenant-business.local-credentials-directory=/private/tmp/unused-retention-test",
                            "nexa.tenant-business.fulfillment-delivery.enabled=true",
                            "nexa.tenant-business.business-documents.enabled=" + ((workers & 1) != 0),
                            "nexa.tenant-business.business-traceability.enabled=" + ((workers & 2) != 0),
                            "nexa.tenant-business.warehouse-operations.enabled=" + ((workers & 4) != 0))
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context).hasSingleBean(TenantBusinessDocumentWorkerScopeQuery.class);
                        assertThat(context).hasSingleBean(DriverCoordinateRetentionWorker.class);
                        assertThat(context).hasSingleBean(TenantDriverCoordinateRetentionScheduler.class);
                    });
        }
    }
}
