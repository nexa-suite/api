package com.nexa.api.bootstrap.runtime.boundaries;

import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery.Scope;
import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/** One bounded BC-06 retention batch per READY scope; failed Tenants cannot starve later pages. */
@Component
@Profile("local")
@ConditionalOnProperty(name = "nexa.tenant-business.fulfillment-delivery.enabled", havingValue = "true")
public final class TenantDriverCoordinateRetentionScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(TenantDriverCoordinateRetentionScheduler.class);
    private static final int PAGE_SIZE = 50;
    private final TenantBusinessDocumentWorkerScopeQuery scopes;
    private final DriverCoordinateRetentionWorker worker;
    private Scope after;

    public TenantDriverCoordinateRetentionScheduler(TenantBusinessDocumentWorkerScopeQuery scopes,
            DriverCoordinateRetentionWorker worker) {
        this.scopes = Objects.requireNonNull(scopes);
        this.worker = Objects.requireNonNull(worker);
    }

    @Scheduled(fixedDelayString = "${nexa.fulfillment.coordinate-retention-worker-delay-ms:30000}")
    public synchronized void processNextWorkspacePage() {
        List<Scope> page = List.copyOf(scopes.listReadyWorkspaces(after == null ? null : after.tenantId(),
                after == null ? null : after.workspaceId(), PAGE_SIZE));
        if (page.size() > PAGE_SIZE) throw new IllegalStateException("Coordinate-retention scope page exceeds its limit");
        for (Scope scope : page) {
            try {
                worker.purgeExpiredCoordinates(scope.tenantId(), scope.workspaceId(), 1000);
            } catch (RuntimeException failure) {
                LOGGER.atWarn().addKeyValue("tenantId", scope.tenantId()).addKeyValue("workspaceId", scope.workspaceId())
                        .addKeyValue("exceptionClass", failure.getClass().getName())
                        .log("Tenant coordinate-retention scope failed; it will retry on a later scan");
            }
        }
        after = page.size() < PAGE_SIZE ? null : page.getLast();
    }
}
