package com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionUseCase.Assignment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SalesSupervisionStore {
    record Membership(UUID userId, long version) { }
    record Binding(UUID bom, long salesVersion, long bomVersion) { }

    List<Assignment> list(CurrentAccessContext context, UUID bom);
    void lockWorkspace(CurrentAccessContext context);
    Optional<Membership> activeMember(CurrentAccessContext context, UUID member, String role);
    Optional<Binding> binding(CurrentAccessContext context, UUID sales);
    void save(CurrentAccessContext context, UUID sales, Binding binding);
    void delete(CurrentAccessContext context, UUID sales);
}
