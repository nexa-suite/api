package com.nexa.api.bootstrap.runtime.boundaries;

import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseRouter;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabasePurchaseRequestExpiryPolicyResolver;
import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseSchemaManifestMismatchException;
import com.nexa.api.shared.application.error.TenantBusinessDatabaseUnavailableException;
import com.nexa.api.payments.application.exception.BuyerWalletRefundUnavailableException;
import com.nexa.api.salescommitment.application.exception.PurchaseRequestExpiredException;
import com.nexa.api.salescommitment.application.salesorder.model.FulfillmentCandidateView;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderEventView;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderFilter;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderView;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderWalletRefundView;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderWalletRefundCandidateView;
import com.nexa.api.salescommitment.application.model.SalesPage;
import com.nexa.api.salescommitment.application.salesorder.port.SalesOrderUseCase;
import com.nexa.api.salescommitment.tenantdatabase.TenantSalesCommitmentCompositionFactory;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionDirectory;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipRole;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.PermissionKey;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.Surface;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Function;
import java.util.function.BiFunction;

/** Routes Sales Order reads, transitions, and PR conversion through the Tenant transaction. */
public final class TenantBoundSalesOrderUseCase implements SalesOrderUseCase {
    private final TenantBusinessDatabaseRouter router;
    private final TenantBusinessDatabasePurchaseRequestExpiryPolicyResolver expiryPolicies;
    private final TenantSalesCommitmentCompositionProvider compositions;
    private final SalesSupervisionDirectory supervision;

    public TenantBoundSalesOrderUseCase(TenantBusinessDatabaseRouter router,
            TenantBusinessDatabasePurchaseRequestExpiryPolicyResolver expiryPolicies,
            TenantSalesCommitmentCompositionProvider compositions, SalesSupervisionDirectory supervision) {
        this.router = java.util.Objects.requireNonNull(router);
        this.expiryPolicies = java.util.Objects.requireNonNull(expiryPolicies);
        this.compositions = java.util.Objects.requireNonNull(compositions);
        this.supervision = java.util.Objects.requireNonNull(supervision);
    }

    @Override public SalesOrderView convert(CurrentAccessContext c, String request, long version,
            String key, String note) {
        ConversionOutcome outcome = expiryPolicies.<ConversionOutcome>inTransaction(c, jdbc -> {
            try {
                return new ConversionCompleted(
                        compositions.bindTo(jdbc).salesOrders().convert(c, request, version, key, note));
            } catch (PurchaseRequestExpiredException expired) {
                return new ConversionExpired(expired);
            }
        });
        if (outcome instanceof ConversionExpired expired) throw expired.failure();
        return ((ConversionCompleted) outcome).order();
    }
    @Override public SalesPage<SalesOrderView> list(CurrentAccessContext c, SalesOrderFilter filter) {
        return read(c, useCase -> useCase.list(c, filter),
                (useCase, salesIds) -> useCase.listSupervised(c, salesIds, filter));
    }
    @Override public SalesOrderView detail(CurrentAccessContext c, String id) {
        return read(c, useCase -> useCase.detail(c, id),
                (useCase, salesIds) -> useCase.detailSupervised(c, salesIds, id));
    }
    @Override public SalesOrderView transition(CurrentAccessContext c, String id, String action,
            String reason, long version) {
        return transition(c, id, action, reason, version, null);
    }
    @Override public SalesOrderView transition(CurrentAccessContext c, String id, String action,
            String reason, long version, String key) {
        if ("cancel".equalsIgnoreCase(action == null ? "" : action.trim())
                && c.surface() == Surface.PLATFORM && c.hasRole(MembershipRole.BUSINESS_OPERATIONS_MANAGER)
                && !c.hasRole(MembershipRole.COMPANY_OWNER)) {
            c.requirePermission(PermissionKey.SALES_ORDER_CANCEL);
            c.requirePermission(PermissionKey.SALES_ORDER_SUPERVISED_READ);
            var salesIds = supervision.activeSalesIds(c);
            return call(c, useCase -> useCase.cancelSupervised(c, salesIds, id, version, key));
        }
        return call(c, useCase -> useCase.transition(c, id, action, reason, version, key));
    }
    @Override public SalesOrderWalletRefundView refundBuyerWallet(CurrentAccessContext c, String id,
            BigDecimal amountPEN, String reason, String key) {
        return callRefundCapability(c, useCase -> useCase.refundBuyerWallet(c, id, amountPEN, reason, key));
    }
    @Override public SalesPage<SalesOrderWalletRefundCandidateView> walletRefundCandidates(CurrentAccessContext c,
            int page, int size) {
        return callRefundCapability(c, useCase -> useCase.walletRefundCandidates(c, page, size));
    }
    @Override public List<SalesOrderEventView> events(CurrentAccessContext c, String id) {
        return read(c, useCase -> useCase.events(c, id),
                (useCase, salesIds) -> useCase.eventsSupervised(c, salesIds, id));
    }
    @Override public SalesPage<FulfillmentCandidateView> fulfillmentCandidates(CurrentAccessContext c,
            SalesOrderFilter filter) {
        return call(c, useCase -> useCase.fulfillmentCandidates(c, filter));
    }

    private <T> T read(CurrentAccessContext context, Function<TenantQueries, T> regular,
            BiFunction<TenantQueries, List<String>, T> supervised) {
        if (context.surface() == Surface.PLATFORM
                && context.hasRole(MembershipRole.BUSINESS_OPERATIONS_MANAGER)
                && context.allows(PermissionKey.SALES_ORDER_SUPERVISED_READ)
                && !(context.hasRole(MembershipRole.COMPANY_OWNER) && context.allows(PermissionKey.SALES_ORDER_READ))) {
            var salesIds = supervision.activeSalesIds(context);
            return call(context, useCase -> supervised.apply(useCase, salesIds));
        }
        return call(context, regular);
    }

    private <T> T call(CurrentAccessContext context, Function<TenantQueries, T> action) {
        return router.inTransaction(context, jdbc -> action.apply(compositions.bindTo(jdbc).salesOrders()));
    }

    private <T> T callRefundCapability(CurrentAccessContext context,
            Function<TenantQueries, T> action) {
        try {
            return call(context, action);
        } catch (TenantBusinessDatabaseUnavailableException
                | TenantBusinessDatabaseSchemaManifestMismatchException unavailable) {
            throw new BuyerWalletRefundUnavailableException(unavailable);
        }
    }

    private sealed interface ConversionOutcome permits ConversionCompleted, ConversionExpired { }
    private record ConversionCompleted(SalesOrderView order) implements ConversionOutcome { }
    private record ConversionExpired(PurchaseRequestExpiredException failure) implements ConversionOutcome { }
}
