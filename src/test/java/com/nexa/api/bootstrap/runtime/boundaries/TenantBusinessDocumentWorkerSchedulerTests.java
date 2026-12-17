package com.nexa.api.bootstrap.runtime.boundaries;

import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentOrganizationSnapshotQuery;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerRouter;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery.Scope;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.OrganizationDocumentSourceQuery;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TenantBusinessDocumentWorkerSchedulerTests {
    private final TenantBusinessDocumentWorkerScopeQuery scopes = mock(TenantBusinessDocumentWorkerScopeQuery.class);
    private final TenantBusinessDocumentWorkerRouter router = mock(TenantBusinessDocumentWorkerRouter.class);
    private final TenantBusinessDocumentOrganizationSnapshotQuery snapshots =
            mock(TenantBusinessDocumentOrganizationSnapshotQuery.class);
    private final TenantBusinessDocumentBindingsFactory bindings = mock(TenantBusinessDocumentBindingsFactory.class);
    private final TenantBusinessDocumentWorkerScheduler scheduler = new TenantBusinessDocumentWorkerScheduler(
            scopes, router, snapshots, bindings);

    @org.junit.jupiter.api.BeforeEach
    void readyScopes() {
        when(scopes.isReadyWorkspace(any(), any())).thenReturn(true);
        when(bindings.prepareStorage(any(), any())).thenReturn(mock(com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorage.class));
    }

    @Test
    void failedTenantEvidenceRouteDoesNotStarveOtherTenantsOrLaterPages() {
        List<Scope> page = IntStream.range(0, 50).mapToObj(ignored -> scope()).toList();
        Scope first = page.getFirst();
        Scope last = page.getLast();
        Scope nextPage = scope();
        when(scopes.listReadyWorkspaces(null, null, 50)).thenReturn(page);
        when(scopes.listReadyWorkspaces(last.tenantId(), last.workspaceId(), 50)).thenReturn(List.of(nextPage));
        when(snapshots.find(any(), any())).thenReturn(Optional.empty());
        when(router.inTransaction(eq(first.tenantId()), eq(first.workspaceId()), any()))
                .thenThrow(new IllegalStateException("private diagnostic must not be logged"));

        scheduler.processNextWorkspacePage();
        scheduler.processNextWorkspacePage();

        for (Scope scope : page.subList(1, page.size())) {
            verify(router).inTransaction(eq(scope.tenantId()), eq(scope.workspaceId()), any());
        }
        verify(router).inTransaction(eq(nextPage.tenantId()), eq(nextPage.workspaceId()), any());
        verify(snapshots).find(first.tenantId(), first.workspaceId());
        verify(scopes).listReadyWorkspaces(last.tenantId(), last.workspaceId(), 50);
    }

    @Test
    void failedOrganizationSnapshotDoesNotStarveNextTenantGeneration() {
        Scope first = scope();
        Scope second = scope();
        when(scopes.listReadyWorkspaces(null, null, 50)).thenReturn(List.of(first, second));
        when(snapshots.find(first.tenantId(), first.workspaceId())).thenThrow(new IllegalStateException("unavailable"));
        when(snapshots.find(second.tenantId(), second.workspaceId()))
                .thenReturn(Optional.of(mock(OrganizationDocumentSourceQuery.Snapshot.class)));

        scheduler.processNextWorkspacePage();

        verify(router, times(2)).inTransaction(eq(second.tenantId()), eq(second.workspaceId()), any());
    }

    @Test
    void failedGenerationRouteDoesNotStarveNextTenant() {
        Scope first = scope();
        Scope second = scope();
        when(scopes.listReadyWorkspaces(null, null, 50)).thenReturn(List.of(first, second));
        when(snapshots.find(any(), any()))
                .thenReturn(Optional.of(mock(OrganizationDocumentSourceQuery.Snapshot.class)));
        when(router.inTransaction(eq(first.tenantId()), eq(first.workspaceId()), any()))
                .thenReturn(Boolean.TRUE).thenThrow(new IllegalStateException("generation failed"));

        scheduler.processNextWorkspacePage();

        verify(router, times(2)).inTransaction(eq(second.tenantId()), eq(second.workspaceId()), any());
    }

    @Test
    void unrecoverableErrorsPropagate() {
        Scope scope = scope();
        when(scopes.listReadyWorkspaces(null, null, 50)).thenReturn(List.of(scope));
        when(router.inTransaction(eq(scope.tenantId()), eq(scope.workspaceId()), any()))
                .thenThrow(new AssertionError("unrecoverable"));

        assertThatThrownBy(scheduler::processNextWorkspacePage).isInstanceOf(AssertionError.class);
        verifyNoInteractions(snapshots);
    }

    private static Scope scope() {
        return new Scope(UUID.randomUUID(), UUID.randomUUID());
    }
}
