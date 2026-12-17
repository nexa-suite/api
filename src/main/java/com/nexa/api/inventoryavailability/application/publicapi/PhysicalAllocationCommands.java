package com.nexa.api.inventoryavailability.application.publicapi;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Inventory-owned physical responsibility boundary.  A commercial backing
 * remains an availability fact; this contract selects the concrete lots and
 * consumes the backing responsibility in the same transaction.
 */
public interface PhysicalAllocationCommands {
    AllocationResult getByFulfillment(UUID tenantId, UUID workspaceId, UUID fulfillmentId, UUID actorMembershipId);

    /**
     * Acquires the allocation row lock for a fulfillment-scoped transaction.
     * Cross-context lifecycle commands use this before locking fulfillment so
     * physical allocation and fulfillment operations share one lock order.
     */
    void lockForFulfillment(UUID tenantId, UUID workspaceId, UUID fulfillmentId, UUID actorMembershipId);

    /**
     * Acquires every fulfillment lot and any candidate lots for a picking
     * command in the canonical inventory-lot order before per-line validation.
     * This keeps multi-line and FEFO-override commands deadlock-free across
     * concurrent fulfillments.
     */
    void lockLotsForPicking(UUID tenantId, UUID workspaceId, UUID fulfillmentId, UUID actorMembershipId,
                            List<UUID> candidateLotIds);

    AllocationResult allocate(AllocationRequest request);

    /**
     * Validates one physical pick against the current allocation. A FEFO
     * override is deliberately narrow: the caller must already be authorized
     * for the inventory-adjust capability, provide a reason, and the adapter
     * must atomically rebind the complete unpicked line to a sellable lot in
     * the same SKU and warehouse. The implementation locks the allocation,
     * line and candidate lots for the caller transaction.
     */
    PickingScanValidationResult validatePickingScan(PickingScanValidationRequest request);

    AllocationResult consumeForDispatch(ConsumeRequest request);

    /**
     * Releases the physically reserved quantity that a picker could not
     * pick. The allocation remains open until dispatch consumes the picked
     * quantity, so an incomplete pick can never consume stock by accident.
     */
    AllocationResult reconcileUnpicked(ReconcileUnpickedRequest request);

    void release(ReleaseRequest request);

    void expectDeliveryReturn(ExpectedDeliveryReturn request);

    record ExpectedDeliveryReturn(UUID tenantId, UUID workspaceId, UUID allocationId,
                                  UUID attemptId, UUID skuId, String orderNumber, BigDecimal quantity) {}

    record AllocationRequest(UUID tenantId, UUID workspaceId, UUID salesOrderId,
                             UUID commercialCommitmentId, UUID inventoryBackingId,
                             UUID fulfillmentId, UUID allocationId, UUID actorMembershipId,
                             String idempotencyKey, String requestHash, List<RequestedLine> lines,
                             Instant now) {
        public AllocationRequest {
            if (tenantId == null || workspaceId == null || salesOrderId == null
                    || commercialCommitmentId == null || inventoryBackingId == null
                    || fulfillmentId == null || allocationId == null || actorMembershipId == null
                    || idempotencyKey == null || idempotencyKey.isBlank()
                    || requestHash == null || !requestHash.matches("[0-9a-f]{64}")
                    || lines == null || lines.isEmpty() || now == null) {
                throw new IllegalArgumentException("Physical allocation request is incomplete");
            }
            idempotencyKey = idempotencyKey.trim();
            lines = List.copyOf(lines);
        }
    }

    record RequestedLine(UUID skuId, String catalogItemId, BigDecimal quantity, String unit) {
        public RequestedLine {
            if (skuId == null || catalogItemId == null || catalogItemId.isBlank()
                    || quantity == null || quantity.signum() <= 0 || unit == null || unit.isBlank()) {
                throw new IllegalArgumentException("Physical allocation line is incomplete");
            }
            catalogItemId = catalogItemId.trim();
            unit = unit.trim();
        }
    }

    record ConsumeRequest(UUID tenantId, UUID workspaceId, UUID fulfillmentId,
                          UUID actorMembershipId, String idempotencyKey, String requestHash,
                          long expectedVersion, Instant now) { }

    record ReleaseRequest(UUID tenantId, UUID workspaceId, UUID fulfillmentId,
                          UUID actorMembershipId, String idempotencyKey, String requestHash,
                          long expectedVersion, String reason, Instant now) { }

    record ReconcileUnpickedRequest(UUID tenantId, UUID workspaceId, UUID fulfillmentId,
                                   UUID actorMembershipId, String idempotencyKey, String requestHash,
                                   long expectedVersion, String reason, List<UnpickedLine> lines,
                                   Instant now) {
        public ReconcileUnpickedRequest {
            if (tenantId == null || workspaceId == null || fulfillmentId == null || actorMembershipId == null
                    || idempotencyKey == null || idempotencyKey.isBlank()
                    || requestHash == null || !requestHash.matches("[0-9a-f]{64}")
                    || lines == null || lines.isEmpty() || now == null) {
                throw new IllegalArgumentException("Unpicked reconciliation request is incomplete");
            }
            idempotencyKey = idempotencyKey.trim();
            reason = reason == null ? "Unpicked quantity reconciled" : reason.trim();
            lines = List.copyOf(lines);
        }
    }

    record UnpickedLine(UUID fulfillmentLineId, UUID skuId, String catalogItemId,
                        BigDecimal quantity, String unit) {
        public UnpickedLine {
            if (fulfillmentLineId == null || skuId == null || catalogItemId == null || catalogItemId.isBlank()
                    || quantity == null || quantity.signum() <= 0 || unit == null || unit.isBlank()) {
                throw new IllegalArgumentException("Unpicked line is incomplete");
            }
            catalogItemId = catalogItemId.trim();
            unit = unit.trim();
        }
    }

    record AllocationResult(UUID allocationId, UUID inventoryBackingId, String status,
                            List<Line> lines, long version) {
        public AllocationResult { lines = List.copyOf(lines == null ? List.of() : lines); }
    }

    record PickingScanValidationRequest(UUID tenantId, UUID workspaceId, UUID fulfillmentId,
                                        UUID physicalAllocationLineId, UUID skuId, UUID lotId,
                                        UUID warehouseId, BigDecimal quantity, String unit,
                                        long expectedAllocationVersion, Instant now,
                                        UUID actorMembershipId, boolean overrideRequested,
                                        String overrideReason) {
        public PickingScanValidationRequest(UUID tenantId, UUID workspaceId, UUID fulfillmentId,
                                            UUID physicalAllocationLineId, UUID skuId, UUID lotId,
                                            UUID warehouseId, BigDecimal quantity, String unit,
                                            long expectedAllocationVersion, Instant now) {
            this(tenantId, workspaceId, fulfillmentId, physicalAllocationLineId, skuId, lotId,
                    warehouseId, quantity, unit, expectedAllocationVersion, now, null, false, null);
        }

        public PickingScanValidationRequest {
            if (tenantId == null || workspaceId == null || fulfillmentId == null
                || physicalAllocationLineId == null || skuId == null || lotId == null
                || warehouseId == null || quantity == null || quantity.signum() <= 0 || unit == null || unit.isBlank()
                || expectedAllocationVersion < 0 || now == null) {
                throw new IllegalArgumentException("Picking scan validation request is incomplete");
            }
            unit = unit.trim();
        }
    }

    record PickingScanValidationResult(String outcome, UUID physicalAllocationLineId, UUID lotId,
                                       UUID warehouseId, BigDecimal allocatedQuantity,
                                       BigDecimal remainingQuantity, long allocationVersion) { }

    record Line(UUID id, UUID skuId, String catalogItemId, UUID warehouseId, UUID zoneId, UUID lotId,
                BigDecimal quantity, BigDecimal releasedQuantity, BigDecimal consumedQuantity,
                String unit, java.time.LocalDate expirationDate,
                String productName, String skuCode, String imageFileName, String presentation, String brandName,
                String warehouseName, String zoneName, String batchNumber) {
        public Line(UUID id, UUID skuId, String catalogItemId, UUID warehouseId, UUID zoneId, UUID lotId,
                    BigDecimal quantity, BigDecimal releasedQuantity, BigDecimal consumedQuantity,
                    String unit, java.time.LocalDate expirationDate) {
            this(id, skuId, catalogItemId, warehouseId, zoneId, lotId, quantity, releasedQuantity, consumedQuantity,
                    unit, expirationDate, null, null, null, null, null, null, null, null);
        }
        public Line withDisplayMetadata(String name, String code, String image, String displayPresentation,
                                        String brand, String warehouse, String zone, String batch) {
            return new Line(id, skuId, catalogItemId, warehouseId, zoneId, lotId, quantity, releasedQuantity,
                    consumedQuantity, unit, expirationDate, name, code, image, displayPresentation, brand, warehouse, zone, batch);
        }
        public Line(UUID skuId, String catalogItemId, UUID warehouseId, UUID zoneId, UUID lotId,
                    BigDecimal quantity, BigDecimal releasedQuantity, BigDecimal consumedQuantity,
                    String unit, java.time.LocalDate expirationDate) {
            this(null, skuId, catalogItemId, warehouseId, zoneId, lotId, quantity,
                    releasedQuantity, consumedQuantity, unit, expirationDate);
        }
    }
}
