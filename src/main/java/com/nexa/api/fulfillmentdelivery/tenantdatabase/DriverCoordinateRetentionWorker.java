package com.nexa.api.fulfillmentdelivery.tenantdatabase;

import java.util.UUID;

/** Removes only already-expired coordinates in one verified Tenant/Workspace. */
@org.springframework.modulith.NamedInterface(value = "fulfillment-tenant-composition", propagate = false)
public interface DriverCoordinateRetentionWorker {
    int purgeExpiredCoordinates(UUID tenantId, UUID workspaceId, int limit);
}
