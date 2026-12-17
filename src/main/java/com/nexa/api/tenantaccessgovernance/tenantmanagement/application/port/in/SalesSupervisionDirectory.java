package com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;

import java.util.List;

/** Resource authorization facts for a verified Platform BOM's current workspace. */
@org.springframework.modulith.NamedInterface(value = "access-contracts", propagate = false)
@FunctionalInterface
public interface SalesSupervisionDirectory {
    List<String> activeSalesIds(CurrentAccessContext context);
}
