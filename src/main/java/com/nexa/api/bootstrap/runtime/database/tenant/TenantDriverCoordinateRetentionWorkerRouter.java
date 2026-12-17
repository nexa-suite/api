package com.nexa.api.bootstrap.runtime.database.tenant;

import com.nexa.api.bootstrap.runtime.database.RlsScopedDataSource;
import com.nexa.api.bootstrap.runtime.database.tenant.local.TenantBusinessDatabaseMigrationRequirements;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery;
import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorker;
import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorkerFactory;
import com.nexa.api.shared.application.error.TenantBusinessDatabaseUnavailableException;
import com.nexa.api.shared.context.RlsRequestScope;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.TenantId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.WorkspaceId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Objects;
import java.util.UUID;

/** BC-06 retention route sharing bounded pools, physical identity checks and scoped connection cleanup. */
public final class TenantDriverCoordinateRetentionWorkerRouter implements DriverCoordinateRetentionWorker, AutoCloseable {
    private static final String ROLE = "nexa_driver_coordinate_retention_worker";
    private final TenantBusinessDatabaseBindingRegistry bindings;
    private final TenantBusinessDocumentWorkerScopeQuery scopes;
    private final TenantBusinessDatabasePoolRegistry pools;
    private final String manifestDigest;
    private final DriverCoordinateRetentionWorkerFactory workers;

    public TenantDriverCoordinateRetentionWorkerRouter(TenantBusinessDatabaseBindingRegistry bindings,
            TenantBusinessDatabaseDataSourceFactory dataSources, TenantBusinessDocumentWorkerScopeQuery scopes,
            int maximumCachedPools, DriverCoordinateRetentionWorkerFactory workers) {
        this.bindings = Objects.requireNonNull(bindings);
        this.workers = Objects.requireNonNull(workers);
        this.scopes = Objects.requireNonNull(scopes);
        this.pools = new TenantBusinessDatabasePoolRegistry(dataSources, maximumCachedPools);
        var requirements = TenantBusinessDatabaseMigrationRequirements.load();
        requirements.verifyRequiredSqlAssets();
        this.manifestDigest = requirements.schemaManifestDigest();
    }

    @Override
    public int purgeExpiredCoordinates(UUID tenantIdValue, UUID workspaceIdValue, int limit) {
        TenantBusinessDatabaseRouter.ensureRouteCanStart();
        TenantId tenantId = new TenantId(Objects.requireNonNull(tenantIdValue));
        WorkspaceId workspaceId = new WorkspaceId(Objects.requireNonNull(workspaceIdValue));
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Retention batch must be between 1 and 1000");
        RlsRequestScope.Scope previous = RlsRequestScope.current();
        boolean previousCrossScope = RlsRequestScope.crossScopeWorkspaceScanEnabled();
        try {
            RlsRequestScope.clearCrossScopeWorkspaceScan();
            RlsRequestScope.set(tenantIdValue, workspaceIdValue);
            TenantBusinessDatabaseBinding binding = requireReady(tenantId, workspaceId);
            var workerBinding = new TenantBusinessDatabaseBinding(tenantId, binding.databaseIdentity(),
                    "local-tenant-driver-coordinate-retention-worker:" + tenantIdValue, manifestDigest);
            try (var lease = pools.acquire(workerBinding)) {
                // Pool acquisition may be slow; recheck authority before starting a business transaction.
                if (!binding.equals(requireReady(tenantId, workspaceId))) throw unavailable();
                DataSource scoped = RlsScopedDataSource.forVerifiedSystemTenant(
                        lease.dataSource(workspaceId), tenantId, workspaceId);
                var transaction = new TransactionTemplate(new DataSourceTransactionManager(scoped));
                transaction.setTimeout(10);
                TenantBusinessDatabaseRouter.enterRoutedTransaction(workerBinding);
                try {
                    return Objects.requireNonNull(transaction.execute(status -> {
                        JdbcTemplate jdbc = new JdbcTemplate(scoped);
                        requireDedicatedRole(jdbc);
                        jdbc.execute("SET LOCAL lock_timeout = '2s'");
                        jdbc.execute("SET LOCAL statement_timeout = '5s'");
                        return workers.bindTo(jdbc)
                                .purgeExpiredCoordinates(tenantIdValue, workspaceIdValue, limit);
                    }));
                } finally {
                    TenantBusinessDatabaseRouter.exitRoutedTransaction();
                }
            }
        } catch (RuntimeException failure) {
            pools.retireTenant(tenantId);
            throw failure;
        } finally {
            RlsRequestScope.clear();
            if (previous != null) RlsRequestScope.set(previous.tenantId(), previous.workspaceId());
            if (previousCrossScope) RlsRequestScope.enableCrossScopeWorkspaceScan();
        }
    }

    private TenantBusinessDatabaseBinding requireReady(TenantId tenantId, WorkspaceId workspaceId) {
        if (!scopes.isReadyWorkspace(tenantId.value(), workspaceId.value())) throw unavailable();
        var binding = bindings.findReadyBinding(tenantId).filter(value -> value.tenantId().equals(tenantId))
                .orElseThrow(TenantDriverCoordinateRetentionWorkerRouter::unavailable);
        if (!manifestDigest.equals(binding.verifiedSchemaManifestSha256())) {
            throw new TenantBusinessDatabaseSchemaManifestMismatchException();
        }
        return binding;
    }

    private static void requireDedicatedRole(JdbcTemplate jdbc) {
        Boolean safe = jdbc.queryForObject("select current_user=? and session_user=current_user and rolcanlogin and not rolinherit "
                + "and not rolsuper and not rolcreatedb and not rolcreaterole and not rolreplication and not rolbypassrls "
                + "and not exists(select 1 from pg_auth_members where member=pg_roles.oid or roleid=pg_roles.oid) "
                + "and not exists(select 1 from pg_database where datdba=pg_roles.oid) "
                + "and not exists(select 1 from pg_namespace where nspowner=pg_roles.oid "
                + "or has_schema_privilege(pg_roles.oid,oid,'CREATE')) "
                + "and not exists(select 1 from pg_class where relowner=pg_roles.oid) "
                + "and not exists(select 1 from pg_proc where proowner=pg_roles.oid) "
                + "from pg_roles where rolname=current_user", Boolean.class, ROLE);
        if (!Boolean.TRUE.equals(safe)) throw unavailable();
    }

    private static TenantBusinessDatabaseUnavailableException unavailable() {
        return new TenantBusinessDatabaseUnavailableException("Verified READY Tenant coordinate-retention route is unavailable");
    }

    @Override
    public void close() { pools.close(); }
}
