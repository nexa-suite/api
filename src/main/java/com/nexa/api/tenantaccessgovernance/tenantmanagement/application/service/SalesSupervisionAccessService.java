package com.nexa.api.tenantaccessgovernance.tenantmanagement.application.service;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionDirectory;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.SalesSupervisionStore;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipRole;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.Surface;

import java.util.List;

public final class SalesSupervisionAccessService implements SalesSupervisionDirectory {
    private final SalesSupervisionStore store;

    public SalesSupervisionAccessService(SalesSupervisionStore store) {
        this.store = store;
    }

    @Override
    public List<String> activeSalesIds(CurrentAccessContext context) {
        context.requireSurface(Surface.PLATFORM);
        if (!context.hasRole(MembershipRole.BUSINESS_OPERATIONS_MANAGER)) return List.of();
        return store.list(context, context.membershipId().value()).stream()
                .map(value -> value.salesMembershipId().toString()).toList();
    }
}
