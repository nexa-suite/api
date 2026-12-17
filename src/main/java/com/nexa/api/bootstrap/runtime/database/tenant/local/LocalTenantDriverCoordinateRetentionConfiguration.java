package com.nexa.api.bootstrap.runtime.database.tenant.local;

import com.nexa.api.bootstrap.runtime.database.tenant.HikariTenantBusinessDatabaseDataSourceFactory;
import com.nexa.api.bootstrap.runtime.database.tenant.JdbcTenantBusinessDocumentWorkerScopeQuery;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseBindingRegistry;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantDriverCoordinateRetentionWorkerRouter;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery;
import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorker;
import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorkerFactory;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.nio.file.Path;

/** Local BC-06 wiring; the existing cloud profile rejects fulfillment-delivery activation. */
@Configuration(proxyBeanMethods = false)
@Profile("local")
@ConditionalOnProperty(name = "nexa.tenant-business.fulfillment-delivery.enabled", havingValue = "true")
public class LocalTenantDriverCoordinateRetentionConfiguration {
    @Bean(destroyMethod = "close")
    @ConditionalOnExpression("'${nexa.tenant-business.business-documents.enabled:false}' != 'true' and "
            + "'${nexa.tenant-business.business-traceability.enabled:false}' != 'true' and "
            + "'${nexa.tenant-business.warehouse-operations.enabled:false}' != 'true'")
    TenantBusinessDocumentWorkerScopeQuery tenantDriverCoordinateRetentionScopeQuery(
            @Value("${spring.datasource.url}") String centralJdbcUrl,
            @Value("${NEXA_BUSINESS_DOCUMENTS_SCOPE_READER_PASSWORD:}") String password) {
        if (password == null || password.isBlank()) throw new IllegalStateException("Dedicated READY-scope reader credentials are required");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(centralJdbcUrl);
        config.setUsername("nexa_business_documents_scope_reader");
        config.setPassword(password);
        config.setMaximumPoolSize(2);
        config.setReadOnly(true);
        config.setPoolName("coordinate-retention-scope-reader");
        return new JdbcTenantBusinessDocumentWorkerScopeQuery(new HikariDataSource(config));
    }

    @Bean(destroyMethod = "close")
    DriverCoordinateRetentionWorker tenantDriverCoordinateRetentionWorker(
            TenantBusinessDatabaseBindingRegistry bindings, TenantBusinessDocumentWorkerScopeQuery scopes,
            DriverCoordinateRetentionWorkerFactory workers,
            @Value("${nexa.tenant-business.local-credentials-directory:}") String credentialsDirectory,
            @Value("${nexa.tenant-business.router.maximum-cached-pools:8}") int maximumCachedPools,
            @Value("${nexa.tenant-business.router.maximum-pool-size:4}") int maximumPoolSize) {
        if (credentialsDirectory == null || credentialsDirectory.isBlank()) {
            throw new IllegalStateException("Private Tenant credential directory is required for coordinate retention");
        }
        return new TenantDriverCoordinateRetentionWorkerRouter(bindings,
                new HikariTenantBusinessDatabaseDataSourceFactory(
                        new LocalTenantDriverCoordinateRetentionCredentialsProvider(Path.of(credentialsDirectory)), maximumPoolSize),
                scopes, maximumCachedPools, workers);
    }
}
