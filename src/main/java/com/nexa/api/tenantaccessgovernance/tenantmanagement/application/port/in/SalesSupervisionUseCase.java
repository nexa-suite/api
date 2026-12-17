package com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;

import java.util.List;
import java.util.UUID;

public interface SalesSupervisionUseCase {
    record Assignment(UUID salesMembershipId, UUID bomMembershipId, String salesDisplayName, boolean active) { }

    List<Assignment> list(CurrentAccessContext context);
    void assign(CurrentAccessContext context, UUID sales, UUID bom, String correlation, String trace);
    void revoke(CurrentAccessContext context, UUID sales, String correlation, String trace);
}
