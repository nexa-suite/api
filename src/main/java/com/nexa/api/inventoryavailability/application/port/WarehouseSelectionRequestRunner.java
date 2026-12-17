package com.nexa.api.inventoryavailability.application.port;

import com.nexa.api.inventoryavailability.application.publicapi.WarehouseSelectionQuery.GrantCandidatePage;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;

import java.util.UUID;

/** Resolves warehouse identity on the currently routed authoritative store. */
@org.springframework.modulith.NamedInterface("warehouse-operations")
public interface WarehouseSelectionRequestRunner {
    boolean existsInScope(CurrentAccessContext context, UUID warehouseId);

    GrantCandidatePage grantCandidates(CurrentAccessContext context, int page, int size);
}
