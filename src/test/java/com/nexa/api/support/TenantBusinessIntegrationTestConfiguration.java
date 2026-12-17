package com.nexa.api.support;

import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerRouter;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery;
import com.nexa.api.businesstraceability.tenantdatabase.TenantBusinessTraceabilityWorkerRouter;
import com.nexa.api.bootstrap.local.LocalTenantBusinessFixtureSeeder;
import com.nexa.api.bootstrap.runtime.database.tenant.JdbcPaymentProviderRouteRegistry;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabasePaymentCallbackRouter;
import com.nexa.api.bootstrap.local.seed.ClientAccountSeedLoader;
import com.nexa.api.bootstrap.runtime.database.tenant.HikariTenantBusinessDatabaseDataSourceFactory;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseBindingRegistry;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseCredentialsProvider;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseDocumentWorkerRouter;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabasePolicySnapshotWriterDataSourceFactory;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseTraceabilityWorkerRouter;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseInventoryReservationExpiryWorkerRouter;
import com.nexa.api.catalogcommercialpolicy.infrastructure.seed.CatalogPersistenceBootstrap;
import com.nexa.api.catalogcommercialpolicy.infrastructure.seed.CatalogSkuPersistenceBootstrap;
import com.nexa.api.catalogcommercialpolicy.infrastructure.seed.CatalogTenantLocalFixtureProjection;
import com.nexa.api.catalogcommercialpolicy.infrastructure.seed.CatalogFamilySkuMappingLoader;
import com.nexa.api.catalogcommercialpolicy.tenantdatabase.TenantCatalogLocalFixtureProjection;
import com.nexa.api.inventoryavailability.tenantdatabase.TenantInventoryReservationExpiryWorkerRouter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorage;
import com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorageResolver;
import com.nexa.api.businessdocuments.infrastructure.storage.LocalObjectStorageAdapter;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

/** Maps only explicit integration-fixture references to the host-mapped Tenant PostgreSQL server. */
@TestConfiguration(proxyBeanMethods = false)
class TenantBusinessIntegrationTestConfiguration {
    /** Explicit test-only filesystem resources; provider policy is separately verified against real MinIO. */
    @Bean
    @Primary
    @ConditionalOnProperty(name = "nexa.integration.storage-provider", havingValue = "filesystem", matchIfMissing = true)
    TenantDocumentStorageResolver integrationTenantDocumentStorageResolver() throws IOException {
        Path root = Files.createTempDirectory("nexa-integration-tenant-objects-").toRealPath();
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        return (tenantId, workspaceId) -> {
            // Fixture credentials are available only for a physically provisioned integration Tenant.
            TenantBusinessIntegrationFixture.credentials(TenantBusinessIntegrationFixture.credentialReference(tenantId));
            var adapter = new LocalObjectStorageAdapter(
                    new MockEnvironment().withProperty("nexa.object-storage.root", root.resolve(tenantId.toString()).toString()));
            try {
                Files.setPosixFilePermissions(root.resolve(tenantId.toString()),
                        PosixFilePermissions.fromString("rwx------"));
            } catch (IOException failure) { throw new IllegalStateException("Private fixture storage unavailable", failure); }
            String documents = "documents/" + tenantId + "/" + workspaceId + "/";
            String evidence = "evidence/quarantine/" + tenantId + "/" + workspaceId + "/";
            return new TenantDocumentStorage() {
                private void scope(String key) {
                    if (key == null || !(key.startsWith(documents) || key.startsWith(evidence))) {
                        throw new IllegalStateException("Test object key is outside its fixture scope");
                    }
                }
                public String resourceName() { return "test-tenant-resource:" + tenantId; }
                // Test-only filesystem resource has no remote provider to probe.
                public void verifyReadyIO() { }
                public StoredObject put(String key, InputStream input, long length, String type) {
                    scope(key); return adapter.put(key, input, length, type);
                }
                public InputStream open(String key) { scope(key); return adapter.open(key); }
                public void delete(String key) { scope(key); adapter.delete(key); }
            };
        };
    }

	@Bean(destroyMethod = "close")
	@Primary
	@ConditionalOnProperty(name = "nexa.tenant-business.payments.enabled", havingValue = "true")
	TenantBusinessDatabasePaymentCallbackRouter integrationTenantPaymentCallbackRouter(
			JdbcPaymentProviderRouteRegistry routes, TenantBusinessDatabaseBindingRegistry bindings,
			@Value("${nexa.tenant-business.router.maximum-cached-pools:8}") int maximumCachedPools,
			@Value("${nexa.tenant-business.router.maximum-pool-size:4}") int maximumPoolSize) {
		return new TenantBusinessDatabasePaymentCallbackRouter(routes, bindings,
				new HikariTenantBusinessDatabaseDataSourceFactory(
						TenantBusinessIntegrationFixture::paymentCallbackWorkerCredentials, maximumPoolSize),
				maximumCachedPools);
	}

	@Bean
	TenantCatalogLocalFixtureProjection integrationTenantCatalogLocalFixtureProjection(
			CatalogPersistenceBootstrap catalogSeed, CatalogSkuPersistenceBootstrap skuSeed,
			CatalogFamilySkuMappingLoader catalogMappings) {
		return new CatalogTenantLocalFixtureProjection(catalogSeed, skuSeed, catalogMappings);
	}

	@Bean
	LocalTenantBusinessFixtureSeeder integrationTenantBusinessFixtureSeeder(
			ClientAccountSeedLoader accountSeeds, TenantCatalogLocalFixtureProjection catalogFixtures) {
		return new LocalTenantBusinessFixtureSeeder(accountSeeds, catalogFixtures);
	}

	@Bean(destroyMethod = "close")
	@Primary
	@ConditionalOnProperty(name = "nexa.tenant-business.business-documents.enabled", havingValue = "true")
	TenantBusinessDocumentWorkerRouter integrationTenantBusinessDocumentWorkerRouter(
			TenantBusinessDatabaseBindingRegistry bindings, TenantBusinessDocumentWorkerScopeQuery scopes,
			@Value("${nexa.tenant-business.router.maximum-cached-pools:8}") int maximumCachedPools,
			@Value("${nexa.tenant-business.router.maximum-pool-size:4}") int maximumPoolSize) {
		return new TenantBusinessDatabaseDocumentWorkerRouter(bindings,
				new HikariTenantBusinessDatabaseDataSourceFactory(
						TenantBusinessIntegrationFixture::documentWorkerCredentials, maximumPoolSize),
				scopes, maximumCachedPools);
	}

	@Bean(destroyMethod = "close")
	@Primary
	@ConditionalOnProperty(name = "nexa.tenant-business.business-traceability.enabled", havingValue = "true")
	TenantBusinessTraceabilityWorkerRouter integrationTenantBusinessTraceabilityWorkerRouter(
			TenantBusinessDatabaseBindingRegistry bindings, TenantBusinessDocumentWorkerScopeQuery scopes,
			@Value("${nexa.tenant-business.router.maximum-cached-pools:8}") int maximumCachedPools,
			@Value("${nexa.tenant-business.router.maximum-pool-size:4}") int maximumPoolSize) {
		return new TenantBusinessDatabaseTraceabilityWorkerRouter(bindings,
				new HikariTenantBusinessDatabaseDataSourceFactory(
						TenantBusinessIntegrationFixture::traceabilityWorkerCredentials, maximumPoolSize),
				scopes, maximumCachedPools);
	}

	@Bean(destroyMethod = "close")
	@Primary
	@ConditionalOnProperty(name = "nexa.tenant-business.warehouse-operations.enabled", havingValue = "true")
	TenantInventoryReservationExpiryWorkerRouter integrationTenantInventoryReservationExpiryWorkerRouter(
			TenantBusinessDatabaseBindingRegistry bindings, TenantBusinessDocumentWorkerScopeQuery scopes,
			@Value("${nexa.tenant-business.router.maximum-cached-pools:8}") int maximumCachedPools,
			@Value("${nexa.tenant-business.router.maximum-pool-size:4}") int maximumPoolSize) {
		return new TenantBusinessDatabaseInventoryReservationExpiryWorkerRouter(bindings,
				new HikariTenantBusinessDatabaseDataSourceFactory(
						TenantBusinessIntegrationFixture::reservationExpiryWorkerCredentials, maximumPoolSize),
				scopes, maximumCachedPools);
	}

	@Bean
	@Primary
	TenantBusinessDatabaseCredentialsProvider integrationTenantBusinessDatabaseCredentialsProvider() {
		return TenantBusinessIntegrationFixture::credentials;
	}

	@Bean
	@Primary
	TenantBusinessDatabasePolicySnapshotWriterDataSourceFactory integrationTenantPolicySnapshotWriterDataSourceFactory() {
		return TenantBusinessIntegrationFixture::policyWriterDataSource;
	}
}
