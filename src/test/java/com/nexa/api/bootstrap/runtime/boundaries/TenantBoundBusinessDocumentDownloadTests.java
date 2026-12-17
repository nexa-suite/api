package com.nexa.api.bootstrap.runtime.boundaries;

import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseRouter;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseRouter.TenantBusinessDatabaseSession;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseRouter.TenantBusinessDatabaseSessionWork;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseWork;
import com.nexa.api.businessdocuments.application.model.BusinessDocumentModels;
import com.nexa.api.businessdocuments.application.publicapi.BusinessDocumentUseCase;
import com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorage;
import com.nexa.api.shared.application.error.TenantBusinessDatabaseUnavailableException;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.WarehouseObjectAccess;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.TenantId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.WorkspaceId;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TenantBoundBusinessDocumentDownloadTests {
    @Test
    void lazyDownloadReentersVerifiedRouteAndReauthorizesBeforeOpening() throws Exception {
        var fixture = new Fixture();
        UUID document = UUID.randomUUID();
        Supplier<java.io.InputStream> original = mock(Supplier.class);
        Supplier<java.io.InputStream> refreshed = mock(Supplier.class);
        when(refreshed.get()).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        when(fixture.docs.download(fixture.context, document)).thenReturn(download(original), download(refreshed));

        var response = fixture.bound.download(fixture.context, document);
        verifyNoInteractions(original, refreshed);
        assertThat(response.content().read()).isEqualTo(1);
        verify(fixture.router, times(2)).inTenantSession(eq(fixture.context), any());
        verify(fixture.docs, times(2)).download(fixture.context, document);
        verifyNoInteractions(original);
        verify(refreshed).get();
        verify(fixture.storage).verifyReadyIO();
    }

    @Test
    void revokedRoutePreventsLazyEvidenceStreamFromOpening() {
        var fixture = new Fixture();
        UUID evidence = UUID.randomUUID();
        Supplier<java.io.InputStream> content = mock(Supplier.class);
        when(fixture.docs.downloadEvidence(fixture.context, evidence)).thenReturn(download(content));
        var response = fixture.bound.downloadEvidence(fixture.context, evidence);
        when(fixture.router.inTenantSession(eq(fixture.context), any()))
                .thenThrow(new TenantBusinessDatabaseUnavailableException("revoked"));

        assertThatThrownBy(response::content).isInstanceOf(com.nexa.api.shared.application.error.TechnicalFailureException.class);
        verifyNoInteractions(content);
        verify(fixture.docs).downloadEvidence(fixture.context, evidence);
    }

    @Test
    void metadataReadsAvoidProviderProbeAndIoPreflightRunsBeforeBusinessTransaction() {
        var fixture = new Fixture();
        UUID document = UUID.randomUUID();
        fixture.bound.get(fixture.context, document);
        verify(fixture.storage, never()).verifyReadyIO();
        org.mockito.Mockito.doAnswer(call -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return null;
        }).when(fixture.storage).verifyReadyIO();
        fixture.bound.deleteEvidence(fixture.context, document);
        var order = inOrder(fixture.storage, fixture.docs);
        order.verify(fixture.storage).verifyReadyIO();
        order.verify(fixture.docs).deleteEvidence(fixture.context, document);
    }

    private static BusinessDocumentModels.Download download(Supplier<java.io.InputStream> source) {
        return new BusinessDocumentModels.Download("document.pdf", "application/pdf", source, 1, "checksum");
    }

    private static final class Fixture {
        final CurrentAccessContext context = mock(CurrentAccessContext.class);
        final TenantBusinessDatabaseRouter router = mock(TenantBusinessDatabaseRouter.class);
        final TenantBusinessDocumentBindingsFactory bindings = mock(TenantBusinessDocumentBindingsFactory.class);
        final BusinessDocumentUseCase docs = mock(BusinessDocumentUseCase.class);
        final TenantBoundBusinessDocumentPort bound;
        final TenantDocumentStorage storage = mock(TenantDocumentStorage.class);

        Fixture() {
            var tenant = TenantId.random();
            var workspace = WorkspaceId.random();
            when(context.tenantId()).thenReturn(tenant);
            when(context.workspaceId()).thenReturn(workspace);
            var warehouses = mock(WarehouseObjectAccess.class);
            when(warehouses.activeWarehouseIds(context)).thenReturn(Set.of());
            var jdbc = mock(JdbcTemplate.class);
            when(bindings.prepareStorage(tenant.value(), workspace.value())).thenReturn(storage);
            when(bindings.bindRequest(jdbc, context, Set.of(), storage)).thenReturn(docs);
            var session = mock(TenantBusinessDatabaseSession.class);
            when(session.inTransaction(any())).thenAnswer(call -> {
                org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
                try { return call.<TenantBusinessDatabaseWork<?>>getArgument(0).execute(jdbc); }
                finally { org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false); }
            });
            when(router.inTenantSession(eq(context), any())).thenAnswer(call ->
                    call.<TenantBusinessDatabaseSessionWork<?>>getArgument(1).execute(session));
            bound = new TenantBoundBusinessDocumentPort(router, bindings, warehouses);
        }
    }
}
