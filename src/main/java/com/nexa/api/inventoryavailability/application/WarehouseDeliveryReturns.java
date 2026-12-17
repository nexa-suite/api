package com.nexa.api.inventoryavailability.application;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Warehouse custody of goods that were already consumed by dispatch. */
public interface WarehouseDeliveryReturns {
    Queue list(CurrentAccessContext context, int page, int size);
    Receipt receive(CurrentAccessContext context, UUID attemptId, UUID allocationLineId, BigDecimal quantity,
                    String reason, String key);
    Receipt dispose(CurrentAccessContext context, UUID id, long version, String decision, String reason,
                    String key, String correlation);

    record Queue(List<Candidate> candidates, List<Receipt> receipts, boolean hasNext) {}
    record Candidate(UUID attemptId, UUID allocationLineId, String orderNumber, String warehouseName,
                     String batchNumber, String skuCode, BigDecimal maximumQuantity, String unit) {}
    record Receipt(UUID id, UUID attemptId, UUID allocationLineId, String orderNumber, String warehouseName,
                   String batchNumber, String skuCode, BigDecimal quantity, String unit, String status,
                   long version, String reason, Instant receivedAt, boolean releaseAllowed, String dispositionReason) {}
}
