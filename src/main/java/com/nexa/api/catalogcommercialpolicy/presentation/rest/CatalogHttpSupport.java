package com.nexa.api.catalogcommercialpolicy.presentation.rest;

import com.nexa.api.catalogcommercialpolicy.application.model.CatalogScope;
import com.nexa.api.catalogcommercialpolicy.application.exception.CatalogIdempotencyKeyRequiredException;
import com.nexa.api.catalogcommercialpolicy.application.exception.CatalogPreconditionRequiredException;
import com.nexa.api.catalogcommercialpolicy.application.publicapi.CatalogClientAccountPort;
import com.nexa.api.catalogcommercialpolicy.tenantdatabase.TenantCatalogCommercialPolicyRequestPort;
import com.nexa.api.catalogcommercialpolicy.tenantdatabase.TenantCatalogHttpReadPort;
import com.nexa.api.shared.application.error.TechnicalFailureException;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipRole;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;

import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;


public final class CatalogHttpSupport {
    public static final String ACCESS_CONTEXT = "com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext";

    private CatalogHttpSupport() { }

    public static CatalogScope scope(CurrentAccessContext context) {
        return new CatalogScope(context.tenantId().value(), context.workspaceId().value(), false);
    }

    public static CatalogScope scope(CurrentAccessContext context, ObjectProvider<CatalogClientAccountPort> clientAccounts) {
        boolean buyer = context.hasRole(MembershipRole.BUYER);
        if (!buyer) return scope(context);
        if (clientAccounts == null) throw new AccessDeniedException("Active Buyer relationship is required");
        CatalogClientAccountPort resolver = clientAccounts.getIfAvailable();
        if (resolver == null) throw new AccessDeniedException("Active Buyer relationship is required");
        return resolver.findProfileForMembership(context.tenantId().value(), context.workspaceId().value(), context.membershipId().value())
                .map(profile -> new CatalogScope(context.tenantId().value(), context.workspaceId().value(), true,
                        profile.id(), profile.segment(), profile.buyerTier()))
                .orElseThrow(() -> new AccessDeniedException("Active Buyer relationship is required"));
    }

    public static <T> T tenantRequest(CurrentAccessContext context,
            ObjectProvider<TenantCatalogCommercialPolicyRequestPort> tenantRequests,
            Supplier<T> legacy, Function<TenantCatalogCommercialPolicyRequestPort.Request, T> tenantWork) {
        return tenantRequest(context, tenantRequests, tenantWork);
    }

    public static <T> T tenantRequest(CurrentAccessContext context,
            ObjectProvider<TenantCatalogCommercialPolicyRequestPort> tenantRequests,
            Function<TenantCatalogCommercialPolicyRequestPort.Request, T> tenantWork) {
        TenantCatalogCommercialPolicyRequestPort tenant = tenantRequests == null
                ? null : tenantRequests.getIfAvailable();
        if (tenant == null) throw tenantDatabaseUnavailable();
        return tenant.inRequest(context, tenantWork::apply);
    }

    public static <T> T tenantCatalogReadRequest(CurrentAccessContext context,
            ObjectProvider<TenantCatalogHttpReadPort> tenantReads,
            Function<TenantCatalogHttpReadPort, T> tenantWork) {
        TenantCatalogHttpReadPort tenant = tenantReads == null ? null : tenantReads.getIfAvailable();
        if (tenant == null) throw tenantDatabaseUnavailable();
        return tenantWork.apply(tenant);
    }

    private static TechnicalFailureException tenantDatabaseUnavailable() {
        return new TechnicalFailureException(TechnicalFailureException.Kind.TECHNICAL_CAPABILITY_UNAVAILABLE,
                "Tenant catalog database routing is unavailable");
    }

    public static long version(String value) {
        if (value == null || value.isBlank()) throw new CatalogPreconditionRequiredException();
        try { return Long.parseLong(value.replace("\"", "").trim()); }
        catch (NumberFormatException exception) { throw new CatalogPreconditionRequiredException(); }
    }

    public static String etag(long version) { return "\"" + version + "\""; }

    public static UUID uuid(String value) {
        if (value == null || value.isBlank()) return null;
        try { return UUID.fromString(value); }
        catch (IllegalArgumentException exception) { throw new IllegalArgumentException("Catalog identifier is invalid"); }
    }

    public static void requireIdempotency(String value) {
        if (value == null || value.isBlank() || value.length() > 160) throw new CatalogIdempotencyKeyRequiredException();
    }
}
