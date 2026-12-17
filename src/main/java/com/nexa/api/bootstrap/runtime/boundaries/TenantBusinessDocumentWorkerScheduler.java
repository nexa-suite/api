package com.nexa.api.bootstrap.runtime.boundaries;

import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentOrganizationSnapshotQuery;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerRouter;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery.Scope;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** Bounded keyset scheduler for one evidence scan and one generation job per ready workspace. */
@Component
@Profile("local")
@ConditionalOnProperty(name = "nexa.tenant-business.business-documents.enabled", havingValue = "true")
public final class TenantBusinessDocumentWorkerScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(TenantBusinessDocumentWorkerScheduler.class);
    private static final int PAGE_SIZE = 50;

    private final TenantBusinessDocumentWorkerScopeQuery scopes;
    private final TenantBusinessDocumentWorkerRouter router;
    private final TenantBusinessDocumentOrganizationSnapshotQuery organizationSnapshots;
    private final TenantBusinessDocumentBindingsFactory bindings;
    private final AtomicReference<Scope> after = new AtomicReference<>();

    public TenantBusinessDocumentWorkerScheduler(TenantBusinessDocumentWorkerScopeQuery scopes,
            TenantBusinessDocumentWorkerRouter router,
            TenantBusinessDocumentOrganizationSnapshotQuery organizationSnapshots,
            TenantBusinessDocumentBindingsFactory bindings) {
        this.scopes = Objects.requireNonNull(scopes, "Central document worker scope query is required");
        this.router = Objects.requireNonNull(router, "Dedicated Tenant document worker router is required");
        this.organizationSnapshots = Objects.requireNonNull(organizationSnapshots,
                "Central organization snapshot query is required");
        this.bindings = Objects.requireNonNull(bindings, "Tenant document bindings are required");
    }

    @Scheduled(fixedDelayString = "${nexa.documents.worker-delay-ms:3000}")
    public synchronized void processNextWorkspacePage() {
        Scope cursor = after.get();
        List<Scope> page = List.copyOf(scopes.listReadyWorkspaces(
                cursor == null ? null : cursor.tenantId(), cursor == null ? null : cursor.workspaceId(), PAGE_SIZE));
        if (page.isEmpty()) {
            after.set(null);
            return;
        }
        if (page.size() > PAGE_SIZE) {
            throw new IllegalStateException("Tenant document worker scope query exceeded its bounded page size");
        }
        for (Scope scope : page) process(scope);
        after.set(page.size() < PAGE_SIZE ? null : page.getLast());
    }

    private void process(Scope scope) {
        try {
            if (!scopes.isReadyWorkspace(scope.tenantId(), scope.workspaceId())) return;
            var storage = bindings.prepareStorage(scope.tenantId(), scope.workspaceId());
            storage.verifyReadyIO();
            router.inTransaction(scope.tenantId(), scope.workspaceId(), tenantJdbc -> {
                TenantBusinessDocumentWorkerPort worker = bindings.bindEvidenceWorker(tenantJdbc, storage);
                worker.processPendingEvidenceScans(scope.tenantId(), scope.workspaceId());
                return Boolean.TRUE;
            });
        } catch (RuntimeException failure) {
            retryableFailure(scope, "evidence_scan", failure);
        }

        try {
            var snapshot = organizationSnapshots.find(scope.tenantId(), scope.workspaceId());
            if (snapshot.isEmpty()) return;
            var storage = bindings.prepareStorage(scope.tenantId(), scope.workspaceId());
            storage.verifyReadyIO();
            router.inTransaction(scope.tenantId(), scope.workspaceId(), tenantJdbc -> {
                var worker = bindings.bindWorker(tenantJdbc, scope.tenantId(), scope.workspaceId(), snapshot.get(), storage);
                worker.processPendingGenerationRequests(scope.tenantId(), scope.workspaceId());
                return Boolean.TRUE;
            });
        } catch (RuntimeException failure) {
            retryableFailure(scope, "document_generation", failure);
        }
    }

    private static void retryableFailure(Scope scope, String operation, RuntimeException failure) {
        LOGGER.atWarn()
                .addKeyValue("operation", operation)
                .addKeyValue("tenantId", scope.tenantId())
                .addKeyValue("workspaceId", scope.workspaceId())
                .addKeyValue("exceptionClass", failure.getClass().getName())
                .log("Tenant business-document worker scope failed; it will retry on a later scan");
    }

}
