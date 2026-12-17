package com.nexa.api.tenantaccessgovernance.tenantmanagement.application.service;

import com.nexa.api.shared.application.error.ApiResourceNotFoundException;
import com.nexa.api.tenantaccessgovernance.iam.application.port.out.SecurityAuditPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionUseCase;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.SalesSupervisionStore;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.SalesSupervisionStore.Binding;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.AccessPolicyViolation;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipRole;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.Surface;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

public final class SalesSupervisionService implements SalesSupervisionUseCase {
    private final SalesSupervisionStore store;
    private final SecurityAuditPort audit;
    private final Clock clock;

    public SalesSupervisionService(SalesSupervisionStore store, SecurityAuditPort audit, Clock clock) {
        this.store = store;
        this.audit = audit;
        this.clock = clock;
    }

    @Override
    public List<Assignment> list(CurrentAccessContext context) {
        context.requireSurface(Surface.PLATFORM);
        if (context.hasRole(MembershipRole.COMPANY_OWNER)) {
            return store.list(context, null);
        }
        if (!context.hasRole(MembershipRole.BUSINESS_OPERATIONS_MANAGER)) {
            throw new AccessPolicyViolation("Sales supervision requires Company Owner or Business Operations Manager");
        }
        return store.list(context, context.membershipId().value());
    }

    @Override
    public void assign(CurrentAccessContext context, UUID sales, UUID bom, String correlation, String trace) {
        requireOwner(context);
        if (bom == null || sales.equals(bom)) throw new IllegalArgumentException("Distinct Sales and BOM memberships are required");
        store.lockWorkspace(context);
        recheckOwner(context);
        var seller = store.activeMember(context, sales, "sales")
                .orElseThrow(() -> new ApiResourceNotFoundException("sales-membership"));
        var manager = store.activeMember(context, bom, "business_operations_manager")
                .orElseThrow(() -> new ApiResourceNotFoundException("bom-membership"));
        var previous = store.binding(context, sales).orElse(null);
        var next = new Binding(bom, seller.version(), manager.version());
        if (next.equals(previous)) return;
        store.save(context, sales, next);
        appendAudit(context, sales, seller.userId(), previous, next, correlation, trace);
    }

    @Override
    public void revoke(CurrentAccessContext context, UUID sales, String correlation, String trace) {
        requireOwner(context);
        store.lockWorkspace(context);
        recheckOwner(context);
        var previous = store.binding(context, sales);
        if (previous.isEmpty()) return;
        store.delete(context, sales);
        appendAudit(context, sales, null, previous.orElseThrow(), null, correlation, trace);
    }

    private static void requireOwner(CurrentAccessContext context) {
        context.requireSurface(Surface.PLATFORM);
        if (!context.hasRole(MembershipRole.COMPANY_OWNER)) {
            throw new AccessPolicyViolation("Only Company Owner may change workspace Sales supervision");
        }
    }

    private void recheckOwner(CurrentAccessContext context) {
        if (store.activeMember(context, context.membershipId().value(), "company_owner")
                .filter(member -> member.userId().equals(context.userId().value())).isEmpty()) {
            throw new AccessPolicyViolation("Active Company Owner membership is required");
        }
    }

    private void appendAudit(CurrentAccessContext context, UUID sales, UUID targetUser, Binding previous, Binding next,
            String correlation, String trace) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("actorMembershipId", context.membershipId().value());
        metadata.put("salesMembershipId", sales);
        if (previous != null) metadata.put("previousBomMembershipId", previous.bom());
        if (next != null) metadata.put("bomMembershipId", next.bom());
        String type = next == null ? "sales_supervision.revoked" : "sales_supervision.assigned";
        audit.append(new SecurityAuditPort.Event(type, context.userId().value(), targetUser,
                context.tenantId().value(), context.workspaceId().value(), context.surface().name(),
                correlation, trace, clock.instant(), metadata));
    }
}
