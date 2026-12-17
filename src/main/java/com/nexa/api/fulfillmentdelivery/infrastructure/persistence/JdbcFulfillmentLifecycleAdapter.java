package com.nexa.api.fulfillmentdelivery.infrastructure.persistence;

import com.nexa.api.fulfillmentdelivery.application.model.ContinuationDeliveryModels;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels.FulfillmentView;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels.HandoffEvidence;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels.LineView;
import com.nexa.api.fulfillmentdelivery.application.exception.FulfillmentOperationException;
import com.nexa.api.fulfillmentdelivery.application.port.FulfillmentPersistencePort;
import com.nexa.api.fulfillmentdelivery.application.port.FulfillmentPersistencePort.AssignDriverRequest;
import com.nexa.api.fulfillmentdelivery.application.port.FulfillmentPersistencePort.DispatchPlanChangeRequest;
import com.nexa.api.fulfillmentdelivery.application.port.FulfillmentPersistencePort.FulfillmentDriverAssignmentView;
import com.nexa.api.inventoryavailability.application.publicapi.PhysicalAllocationCommands;
import com.nexa.api.shared.application.port.out.CanonicalOutboxPort;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** SQL adapter for the BC-06 fulfillment aggregate and quantity ledger. */
@Repository
@Profile("!test")
public class JdbcFulfillmentLifecycleAdapter implements FulfillmentPersistencePort {
    private final JdbcTemplate jdbc;
    private final CanonicalOutboxPort canonicalOutbox;
    private final Clock clock;
    private final PhysicalAllocationCommands physicalAllocations;

    public JdbcFulfillmentLifecycleAdapter(JdbcTemplate jdbc, Clock clock, PhysicalAllocationCommands physicalAllocations,
                                           CanonicalOutboxPort canonicalOutbox) {
        this.jdbc = jdbc;
        this.canonicalOutbox = canonicalOutbox;
        this.clock = Objects.requireNonNull(clock, "Clock is required");
        this.physicalAllocations = Objects.requireNonNull(physicalAllocations, "Physical allocations are required");
    }

    @Override
    public FulfillmentView find(UUID tenantId, UUID workspaceId, UUID fulfillmentId) {
        return load(tenantId, workspaceId, fulfillmentId);
    }

    @Override
    public FulfillmentView findBySalesOrder(UUID tenantId, UUID workspaceId, UUID salesOrderId) {
        return jdbc.query("select id from logistics.fulfillment where tenant_id=? and workspace_id=? and sales_order_id=? order by created_at desc,id desc limit 1",
                        (rs, row) -> rs.getObject(1, UUID.class), tenantId, workspaceId, salesOrderId)
                .stream().findFirst().map(id -> load(tenantId, workspaceId, id)).orElse(null);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public FulfillmentView createAllocated(CreateRequest request) {
        validateScope(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.idempotencyKey());
        lockCommand(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "START", request.idempotencyKey());
        IdempotencyRow prior = idempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "START", request.idempotencyKey());
        if (prior != null) {
            ensureHash(prior.requestHash(), request.requestHash());
            return load(request.tenantId(), request.workspaceId(), prior.resourceId());
        }
        if (findBySalesOrder(request.tenantId(), request.workspaceId(), request.salesOrderId()) != null) {
            throw error("FULFILLMENT_ALREADY_EXISTS");
        }
        if (request.lines() == null || request.lines().isEmpty()) throw error("FULFILLMENT_LINES_REQUIRED");
        Instant now = Objects.requireNonNull(request.now(), "now");
        jdbc.update("insert into logistics.fulfillment(id,tenant_id,workspace_id,sales_order_id,physical_allocation_id,status,destination_snapshot,planned_at,created_at,updated_at,allocated_at,version,actor_membership_id) values (?,?,?,?,?,'ALLOCATED',?,?,?,?,?,0,?)",
                request.fulfillmentId(), request.tenantId(), request.workspaceId(), request.salesOrderId(),
                request.physicalAllocationId(), request.destinationSnapshot(), Timestamp.from(now),
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(now), request.actorMembershipId());
        for (CreateLine line : request.lines()) {
            validateLine(line);
            jdbc.update("insert into logistics.fulfillment_line(id,tenant_id,workspace_id,fulfillment_id,sku_id,physical_allocation_id,catalog_item_id,ordered_quantity,backed_quantity,allocated_quantity,unit,created_at) values (?,?,?,?,?,?,?,?,?,?,?,?)",
                    line.id(), request.tenantId(), request.workspaceId(), request.fulfillmentId(), line.skuId(),
                    request.physicalAllocationId(), line.catalogItemId(), line.orderedQuantity(), line.backedQuantity(),
                    line.allocatedQuantity(), line.unit(), Timestamp.from(now));
        }
        insertEvent(request.tenantId(), request.workspaceId(), request.fulfillmentId(), null, "ALLOCATED",
                "FULFILLMENT_ALLOCATED", request.actorMembershipId(), "Physical allocation accepted", now);
        insertIdempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "START",
                request.idempotencyKey(), request.requestHash(), request.fulfillmentId(), now);
        return load(request.tenantId(), request.workspaceId(), request.fulfillmentId());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public FulfillmentView transition(TransitionRequest request) {
        validateScope(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.idempotencyKey());
        lockCommand(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.operation(), request.idempotencyKey());
        IdempotencyRow prior = idempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.operation(), request.idempotencyKey());
        if (prior != null) {
            ensureHash(prior.requestHash(), request.requestHash());
            return load(request.tenantId(), request.workspaceId(), prior.resourceId());
        }
        FulfillmentRow current = lockFulfillment(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        requireTransition(current.status(), request.targetStatus());
        Instant now = Objects.requireNonNull(request.now(), "now");
        String timestampColumn = switch (request.targetStatus()) {
            case "PICKING" -> "started_at";
            case "PACKED" -> "packed_at";
            case "STAGED" -> "staged_at";
            case "READY_FOR_DISPATCH" -> null;
            case "HOLD", "CANCELLED" -> null;
            default -> throw error("FULFILLMENT_TRANSITION_INVALID");
        };
        if ("PACKED".equals(request.targetStatus())) {
            jdbc.update("update logistics.fulfillment_line set packed_quantity=picked_quantity where tenant_id=? and workspace_id=? and fulfillment_id=?",
                    request.tenantId(), request.workspaceId(), request.fulfillmentId());
        } else if ("STAGED".equals(request.targetStatus())) {
            jdbc.update("update logistics.fulfillment_line set staged_quantity=packed_quantity where tenant_id=? and workspace_id=? and fulfillment_id=?",
                    request.tenantId(), request.workspaceId(), request.fulfillmentId());
        } else if ("READY_FOR_DISPATCH".equals(request.targetStatus())
                && Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from logistics.fulfillment_line where tenant_id=? and workspace_id=? and fulfillment_id=? and staged_quantity<>packed_quantity)",
                Boolean.class, request.tenantId(), request.workspaceId(), request.fulfillmentId()))) {
            throw error("FULFILLMENT_LINES_NOT_STAGED");
        }
        String timestampUpdate = timestampColumn == null ? "" : "," + timestampColumn + "=?";
        List<Object> args = new ArrayList<>();
        args.add(request.targetStatus()); args.add(Timestamp.from(now));
        if (timestampColumn != null) args.add(Timestamp.from(now));
        args.add(request.tenantId()); args.add(request.workspaceId()); args.add(request.fulfillmentId()); args.add(request.expectedVersion());
        if (jdbc.update("update logistics.fulfillment set status=?,updated_at=?,version=version+1" + timestampUpdate + " where tenant_id=? and workspace_id=? and id=? and version=?",
                args.toArray()) != 1) throw error("CONCURRENCY_CONFLICT");
        insertEvent(request.tenantId(), request.workspaceId(), request.fulfillmentId(), current.status(), request.targetStatus(),
                request.operation(), request.actorMembershipId(), bounded(request.reason()), now);
        insertIdempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.operation(),
                request.idempotencyKey(), request.requestHash(), request.fulfillmentId(), now);
        return load(request.tenantId(), request.workspaceId(), request.fulfillmentId());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public FulfillmentView confirmPicking(PickingRequest request) {
        validateScope(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.idempotencyKey());
        lockCommand(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "PICK_CONFIRM", request.idempotencyKey());
        IdempotencyRow prior = idempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "PICK_CONFIRM", request.idempotencyKey());
        if (prior != null) {
            ensureHash(prior.requestHash(), request.requestHash());
            return load(request.tenantId(), request.workspaceId(), prior.resourceId());
        }
        // Every fulfillment created since V91 has a physical allocation. Lock
        // it before the fulfillment row for one stable cross-context order.
        physicalAllocations.lockForFulfillment(request.tenantId(), request.workspaceId(), request.fulfillmentId(),
                request.actorMembershipId());
        FulfillmentRow current = lockFulfillment(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        if (!"PICKING".equals(current.status())) throw error("FULFILLMENT_PICKING_REQUIRED");
        List<FulfillmentLineRow> currentLines = lockLines(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        Map<UUID, List<PickedLine>> requested = new HashMap<>();
        for (PickedLine line : request.lines() == null ? List.<PickedLine>of() : request.lines()) {
            if (line == null || line.fulfillmentLineId() == null || line.skuId() == null || line.quantity() == null
                    || line.quantity().signum() < 0 || line.unit() == null || line.unit().isBlank()) {
                throw error("FULFILLMENT_PICKING_LINES_INVALID");
            }
            if (line.fefoOverride() && !hasCompletePhysicalPickingReference(line)) {
                throw error("OVERRIDE_NOT_ALLOWED");
            }
            if (!line.fefoOverride() && line.fefoOverrideReason() != null && !line.fefoOverrideReason().isBlank()) {
                throw error("OVERRIDE_NOT_ALLOWED");
            }
            if (request.allocationVersion() != null && line.quantity().signum() > 0
                    && !hasCompletePhysicalPickingReference(line)) {
                throw error("PHYSICAL_SCAN_REFERENCE_REQUIRED");
            }
            requested.computeIfAbsent(line.fulfillmentLineId(), ignored -> new ArrayList<>()).add(line);
        }
        if (requested.size() != currentLines.size()) throw error("FULFILLMENT_PICKING_LINES_INCOMPLETE");
        if (containsDuplicateLegacyLines(requested)) {
            throw error("FULFILLMENT_PICKING_LINES_INVALID");
        }

        List<PickedLine> effectiveLines = request.lines();
        Long allocationVersion = request.allocationVersion();
        if (!hasPhysicalPickingBinding(request) && current.physicalAllocationId() != null) {
            PhysicalAllocationCommands.AllocationResult allocation = physicalAllocations.getByFulfillment(
                    request.tenantId(), request.workspaceId(), request.fulfillmentId(), request.actorMembershipId());
            effectiveLines = bindLegacyPicking(effectiveLines, allocation);
            requested = groupPickedLines(effectiveLines);
            allocationVersion = allocation.version();
        }
        if (isMixedPickingMode(effectiveLines)) {
            throw error("PHYSICAL_SCAN_REFERENCE_REQUIRED");
        }
        // Lock every allocated lot plus FEFO-override candidates before the
        // per-line validation loop. The request line order is a presentation
        // detail and cannot define the cross-fulfillment lock order.
        physicalAllocations.lockLotsForPicking(request.tenantId(), request.workspaceId(), request.fulfillmentId(),
                request.actorMembershipId(), pickingLotIds(effectiveLines));
        Instant validationNow = clock.instant();
        boolean shortage = false;
        Set<UUID> physicalAllocationLineIds = new HashSet<>();
        Map<UUID, BigDecimal> pickedQuantities = new HashMap<>();
        for (FulfillmentLineRow line : currentLines) {
            List<PickedLine> pickedLines = requested.get(line.id());
            if (pickedLines == null || pickedLines.isEmpty()) throw error("FULFILLMENT_PICKING_LINES_INCOMPLETE");
            BigDecimal pickedQuantity = BigDecimal.ZERO;
            for (PickedLine picked : pickedLines) {
                if (!line.skuId().equals(picked.skuId()) || !line.unit().equalsIgnoreCase(picked.unit())) {
                    throw error("FULFILLMENT_PICKING_QUANTITY_INVALID");
                }
                pickedQuantity = pickedQuantity.add(picked.quantity());
            }
            if (pickedQuantity.compareTo(line.allocatedQuantity()) > 0) {
                throw error("FULFILLMENT_PICKING_QUANTITY_INVALID");
            }
            pickedQuantities.put(line.id(), pickedQuantity);
            for (PickedLine picked : pickedLines) {
                boolean hasPhysicalReference = picked.physicalAllocationLineId() != null || picked.lotId() != null
                        || picked.warehouseId() != null;
                if (picked.fefoOverride() && !hasPhysicalReference) throw error("OVERRIDE_NOT_ALLOWED");
                if (hasPhysicalReference) {
                    if (picked.quantity().signum() <= 0 || picked.physicalAllocationLineId() == null
                            || picked.lotId() == null || picked.warehouseId() == null || allocationVersion == null) {
                        throw error("PHYSICAL_SCAN_REFERENCE_REQUIRED");
                    }
                    if (!physicalAllocationLineIds.add(picked.physicalAllocationLineId())) {
                        throw error("FULFILLMENT_PICKING_LINES_INVALID");
                    }
                    PhysicalAllocationCommands.PickingScanValidationResult validation = physicalAllocations.validatePickingScan(
                            new PhysicalAllocationCommands.PickingScanValidationRequest(request.tenantId(), request.workspaceId(),
                                    request.fulfillmentId(), picked.physicalAllocationLineId(), picked.skuId(), picked.lotId(),
                                    picked.warehouseId(), picked.quantity(), picked.unit(), allocationVersion, validationNow,
                                    request.actorMembershipId(), picked.fefoOverride(), picked.fefoOverrideReason()));
                    if (!"MATCH".equals(validation.outcome()) && !"ALLOWED_OVERRIDE".equals(validation.outcome())) {
                        throw error(validation.outcome());
                    }
                    allocationVersion = validation.allocationVersion();
                }
            }
            shortage |= pickedQuantity.compareTo(line.allocatedQuantity()) < 0;
        }
        Instant now = request.completedAt() == null ? (request.startedAt() == null ? clock.instant() : request.startedAt()) : request.completedAt();
        UUID resultId = UUID.randomUUID();
        String resultStatus = shortage ? "DISCREPANCY" : "CONFIRMED";
        jdbc.update("insert into logistics.picking_result(id,tenant_id,workspace_id,fulfillment_id,status,actor_membership_id,picker_identity_id,started_at,completed_at,idempotency_key,request_hash,created_at) values (?,?,?,?,?,?,?,?,?,?,?,?)",
                resultId, request.tenantId(), request.workspaceId(), request.fulfillmentId(), resultStatus,
                request.actorMembershipId(), request.pickerIdentityId() == null ? request.actorMembershipId() : request.pickerIdentityId(),
                Timestamp.from(request.startedAt() == null ? now : request.startedAt()), Timestamp.from(now),
                request.idempotencyKey(), request.requestHash(), Timestamp.from(now));
        for (FulfillmentLineRow line : currentLines) {
            List<PickedLine> pickedLines = requested.get(line.id());
            BigDecimal pickedQuantity = pickedQuantities.get(line.id());
            for (PickedLine picked : pickedLines) {
                if (picked.quantity().signum() <= 0) continue;
                jdbc.update("insert into logistics.picking_result_line(id,tenant_id,workspace_id,picking_result_id,fulfillment_line_id,quantity,unit,physical_allocation_line_id,lot_id,warehouse_id,created_at) values (?,?,?,?,?,?,?,?,?,?,?)",
                        UUID.randomUUID(), request.tenantId(), request.workspaceId(), resultId, line.id(), picked.quantity(), line.unit(),
                        picked.physicalAllocationLineId(), picked.lotId(), picked.warehouseId(), Timestamp.from(now));
            }
            jdbc.update("update logistics.fulfillment_line set picked_quantity=? where tenant_id=? and workspace_id=? and id=?",
                    pickedQuantity, request.tenantId(), request.workspaceId(), line.id());
            if (pickedQuantity.compareTo(line.allocatedQuantity()) < 0) {
                jdbc.update("insert into logistics.picking_discrepancy(id,tenant_id,workspace_id,fulfillment_id,fulfillment_line_id,picking_result_id,kind,quantity,reason,actor_membership_id,created_at) values (?,?,?,?,?,?, 'SHORTAGE',?,?,?,?)",
                        UUID.randomUUID(), request.tenantId(), request.workspaceId(), request.fulfillmentId(), line.id(), resultId,
                        line.allocatedQuantity().subtract(pickedQuantity), bounded(request.notes() == null ? "Picking shortage" : request.notes()), request.actorMembershipId(), Timestamp.from(now));
            }
        }
        String target = shortage ? "SHORTAGE" : "PICKED";
        if (jdbc.update("update logistics.fulfillment set status=?,picked_at=?,updated_at=?,version=version+1 where tenant_id=? and workspace_id=? and id=? and version=?",
                target, Timestamp.from(now), Timestamp.from(now), request.tenantId(), request.workspaceId(), request.fulfillmentId(), request.expectedVersion()) != 1) {
            throw error("CONCURRENCY_CONFLICT");
        }
        insertEvent(request.tenantId(), request.workspaceId(), request.fulfillmentId(), current.status(), target,
                shortage ? "FULFILLMENT_SHORTAGE" : "PICKING_CONFIRMED", request.actorMembershipId(), bounded(request.notes()), now);
        if (shortage) {
            canonicalOutbox.append("FulfillmentShortage.v1", "Fulfillment", request.fulfillmentId(),
                    request.tenantId(), request.workspaceId(), now, request.idempotencyKey(), null, "1.0",
                    request.idempotencyKey(), Map.of("fulfillmentId", request.fulfillmentId(), "pickingResultId", resultId));
        }
        insertIdempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "PICK_CONFIRM",
                request.idempotencyKey(), request.requestHash(), request.fulfillmentId(), now);
        return load(request.tenantId(), request.workspaceId(), request.fulfillmentId());
    }

    static boolean isMixedPickingMode(Iterable<PickedLine> lines) {
        boolean physical = false;
        boolean legacy = false;
        for (PickedLine line : lines) {
            if (line == null || line.quantity() == null || line.quantity().signum() == 0) continue;
            boolean hasPhysicalReference = hasPhysicalPickingReference(line);
            physical |= hasPhysicalReference;
            legacy |= !hasPhysicalReference;
        }
        return physical && legacy;
    }

    static boolean containsDuplicateLegacyLines(Map<UUID, List<PickedLine>> requested) {
        return requested.values().stream().anyMatch(lines -> lines.size() > 1
                && lines.stream().anyMatch(line -> !hasPhysicalPickingReference(line)));
    }

    private static boolean hasPhysicalPickingBinding(PickingRequest request) {
        return request.allocationVersion() != null || (request.lines() != null && request.lines().stream()
                .anyMatch(line -> line != null && hasPhysicalPickingReference(line)));
    }

    private static boolean hasPhysicalPickingReference(PickedLine line) {
        return line.physicalAllocationLineId() != null || line.lotId() != null || line.warehouseId() != null;
    }

    private static boolean hasCompletePhysicalPickingReference(PickedLine line) {
        return line.physicalAllocationLineId() != null && line.lotId() != null && line.warehouseId() != null;
    }

    private static Map<UUID, List<PickedLine>> groupPickedLines(List<PickedLine> lines) {
        Map<UUID, List<PickedLine>> grouped = new HashMap<>();
        for (PickedLine line : lines) grouped.computeIfAbsent(line.fulfillmentLineId(), ignored -> new ArrayList<>()).add(line);
        return grouped;
    }

    /**
     * Keeps the v0.16.1 request shape while binding positive legacy quantities
     * to the already-created physical allocation. Zero quantities remain
     * logical shortage markers and are reconciled by the shortage command.
     */
    private static List<PickedLine> bindLegacyPicking(List<PickedLine> legacyLines,
                                                       PhysicalAllocationCommands.AllocationResult allocation) {
        Map<UUID, List<PhysicalAllocationCommands.Line>> bySku = new HashMap<>();
        Map<UUID, BigDecimal> remainingByAllocationLine = new HashMap<>();
        for (PhysicalAllocationCommands.Line line : allocation.lines()) {
            bySku.computeIfAbsent(line.skuId(), ignored -> new ArrayList<>()).add(line);
            remainingByAllocationLine.put(line.id(), line.quantity().subtract(line.releasedQuantity())
                    .subtract(line.consumedQuantity()).max(BigDecimal.ZERO));
        }
        List<PickedLine> result = new ArrayList<>();
        for (PickedLine legacy : legacyLines) {
            if (legacy.quantity().signum() == 0) {
                result.add(legacy);
                continue;
            }
            BigDecimal remaining = legacy.quantity();
            for (PhysicalAllocationCommands.Line allocated : bySku.getOrDefault(legacy.skuId(), List.of())) {
                if (!allocated.unit().equalsIgnoreCase(legacy.unit())) continue;
                BigDecimal available = remainingByAllocationLine.getOrDefault(allocated.id(), BigDecimal.ZERO);
                BigDecimal take = available.min(remaining);
                if (take.signum() == 0) continue;
                result.add(new PickedLine(legacy.fulfillmentLineId(), legacy.skuId(), take, legacy.unit(),
                        allocated.id(), allocated.lotId(), allocated.warehouseId(), false, null));
                remainingByAllocationLine.put(allocated.id(), available.subtract(take));
                remaining = remaining.subtract(take);
                if (remaining.signum() == 0) break;
            }
            if (remaining.signum() > 0) throw error("INSUFFICIENT_ALLOCATED_QUANTITY");
        }
        return result;
    }

    private static List<UUID> pickingLotIds(List<PickedLine> lines) {
        if (lines == null) return List.of();
        return lines.stream().filter(Objects::nonNull).map(PickedLine::lotId)
                .filter(Objects::nonNull).distinct().toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ShortageResolutionResult resolveShortage(ShortageResolutionRequest request) {
        validateScope(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.idempotencyKey());
        if (request.lines() == null || request.lines().isEmpty() || request.reason() == null || request.reason().isBlank()) {
            throw error("FULFILLMENT_SHORTAGE_RESOLUTION_INVALID");
        }
        lockCommand(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "SHORTAGE_RESOLVE", request.idempotencyKey());
        IdempotencyRow prior = idempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(),
                "SHORTAGE_RESOLVE", request.idempotencyKey());
        if (prior != null) {
            ensureHash(prior.requestHash(), request.requestHash());
            return new ShortageResolutionResult(load(request.tenantId(), request.workspaceId(), request.fulfillmentId()), prior.resourceId());
        }

        FulfillmentRow current = lockFulfillment(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        if (!"SHORTAGE".equals(current.status())) throw error("FULFILLMENT_SHORTAGE_NOT_OPEN");
        Map<UUID, ShortageLine> requested = new HashMap<>();
        for (ShortageLine line : request.lines()) {
            if (line == null || line.fulfillmentLineId() == null || line.skuId() == null || line.quantity() == null
                    || line.quantity().signum() <= 0 || line.unit() == null || line.unit().isBlank()
                    || requested.put(line.fulfillmentLineId(), line) != null) {
                throw error("FULFILLMENT_SHORTAGE_RESOLUTION_INVALID");
            }
        }
        List<FulfillmentLineRow> currentLines = lockLines(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        List<FulfillmentLineRow> openShortages = currentLines.stream()
                .filter(line -> line.allocatedQuantity().subtract(line.pickedQuantity()).signum() > 0
                        && line.unfulfilledQuantity().signum() == 0)
                .toList();
        if (requested.size() != openShortages.size()) throw error("FULFILLMENT_SHORTAGE_RESOLUTION_INCOMPLETE");

        UUID resolutionId = UUID.randomUUID();
        Instant now = Objects.requireNonNull(request.now(), "now");
        for (FulfillmentLineRow line : openShortages) {
            ShortageLine shortage = requested.get(line.id());
            BigDecimal quantity = line.allocatedQuantity().subtract(line.pickedQuantity());
            if (shortage == null || !line.skuId().equals(shortage.skuId())
                    || !line.unit().equalsIgnoreCase(shortage.unit()) || shortage.quantity().compareTo(quantity) != 0) {
                throw error("FULFILLMENT_SHORTAGE_RESOLUTION_INVALID");
            }
            DiscrepancyRow discrepancy = jdbc.query(
                    "select d.id,d.quantity from logistics.picking_discrepancy d where d.tenant_id=? and d.workspace_id=? and d.fulfillment_id=? and d.fulfillment_line_id=? and d.kind='SHORTAGE' and not exists (select 1 from logistics.picking_discrepancy_resolution r where r.tenant_id=d.tenant_id and r.workspace_id=d.workspace_id and r.discrepancy_id=d.id) order by d.created_at desc,d.id desc limit 1",
                    (rs, row) -> new DiscrepancyRow(rs.getObject("id", UUID.class), rs.getBigDecimal("quantity")),
                    request.tenantId(), request.workspaceId(), request.fulfillmentId(), line.id())
                    .stream().findFirst().orElseThrow(() -> error("FULFILLMENT_SHORTAGE_EVIDENCE_MISSING"));
            if (discrepancy.quantity().compareTo(quantity) != 0) throw error("FULFILLMENT_SHORTAGE_EVIDENCE_INVALID");
            jdbc.update("insert into logistics.picking_discrepancy_resolution(id,tenant_id,workspace_id,discrepancy_id,resolution_id,fulfillment_id,fulfillment_line_id,resolution_type,quantity,reason,actor_membership_id,idempotency_key,request_hash,resolved_at,created_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    UUID.randomUUID(), request.tenantId(), request.workspaceId(), discrepancy.id(), resolutionId,
                    request.fulfillmentId(), line.id(), "FINAL_UNFULFILLED", quantity, bounded(request.reason()),
                    request.actorMembershipId(), request.idempotencyKey(), request.requestHash(), Timestamp.from(now), Timestamp.from(now));
            if (jdbc.update("update logistics.fulfillment_line set unfulfilled_quantity=unfulfilled_quantity+? where tenant_id=? and workspace_id=? and id=? and unfulfilled_quantity=0 and allocated_quantity-picked_quantity=?",
                    quantity, request.tenantId(), request.workspaceId(), line.id(), quantity) != 1) {
                throw error("CONCURRENCY_CONFLICT");
            }
        }
        boolean commerciallyResolved = Boolean.TRUE.equals(jdbc.queryForObject(
                "select not exists (select 1 from logistics.fulfillment_line where tenant_id=? and workspace_id=? and fulfillment_id=? and greatest(ordered_quantity-unfulfilled_quantity-delivered_quantity-rejected_quantity-cancelled_quantity,0)>0)",
                Boolean.class, request.tenantId(), request.workspaceId(), request.fulfillmentId()));
        String nextStatus = commerciallyResolved ? "COMPLETED" : "PICKED";
        String update = commerciallyResolved
                ? "update logistics.fulfillment set status='COMPLETED',completed_at=?,updated_at=?,version=version+1 where tenant_id=? and workspace_id=? and id=? and status='SHORTAGE' and version=?"
                : "update logistics.fulfillment set status='PICKED',updated_at=?,version=version+1 where tenant_id=? and workspace_id=? and id=? and status='SHORTAGE' and version=?";
        Object[] updateArguments = commerciallyResolved
                ? new Object[]{Timestamp.from(now), Timestamp.from(now), request.tenantId(), request.workspaceId(), request.fulfillmentId(), request.expectedVersion()}
                : new Object[]{Timestamp.from(now), request.tenantId(), request.workspaceId(), request.fulfillmentId(), request.expectedVersion()};
        if (jdbc.update(update, updateArguments) != 1) {
            throw error("CONCURRENCY_CONFLICT");
        }
        insertEvent(request.tenantId(), request.workspaceId(), request.fulfillmentId(), current.status(), nextStatus,
                "SHORTAGE_RESOLVED", request.actorMembershipId(), bounded(request.reason()), now);
        insertIdempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "SHORTAGE_RESOLVE",
                request.idempotencyKey(), request.requestHash(), resolutionId, now);
        return new ShortageResolutionResult(load(request.tenantId(), request.workspaceId(), request.fulfillmentId()), resolutionId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public FulfillmentView handOver(HandOverRequest request) {
        validateScope(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.idempotencyKey());
        lockCommand(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "HAND_OVER", request.idempotencyKey());
        IdempotencyRow prior = idempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "HAND_OVER", request.idempotencyKey());
        if (prior != null) {
            ensureHash(prior.requestHash(), request.requestHash());
            return load(request.tenantId(), request.workspaceId(), prior.resourceId());
        }
        FulfillmentRow current = lockFulfillment(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        requireTransition(current.status(), "HANDED_OVER");
        boolean groupedLoad = isGroupedLoad(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        if (groupedLoad && !hasTransferredGroupedLoad(request.tenantId(), request.workspaceId(), request.fulfillmentId())) {
            throw error("FULFILLMENT_TRANSITION_INVALID");
        }
        if (current.version() != request.expectedVersion()
                || !Objects.equals(current.physicalAllocationId(), request.physicalAllocationId())) {
            throw error("DISPATCH_SNAPSHOT_CONCURRENCY_CONFLICT");
        }
        DriverAssignmentRow assignment = request.driverAssignmentId() == null ? null
                : lockDriverAssignment(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        if (request.driverAssignmentId() != null && (assignment == null
                || !request.driverAssignmentId().equals(assignment.id())
                || request.driverAssignmentVersion() != assignment.fulfillmentVersion() + 1
                || assignment.fulfillmentVersion() + 1 != request.expectedVersion()
                || !Objects.equals(assignment.physicalAllocationId(), request.physicalAllocationId())
                || assignment.physicalAllocationVersion() != request.physicalAllocationVersion())) {
            throw error("FULFILLMENT_DRIVER_ASSIGNMENT_STALE");
        }
        UUID currentCheckId = jdbc.query("select id from logistics.fulfillment_outgoing_goods_check "
                        + "where tenant_id=? and workspace_id=? and fulfillment_id=? and fulfillment_version=? "
                        + "and physical_allocation_id=? and physical_allocation_version=? and matches=true "
                        + "and not exists(select 1 from logistics.fulfillment_outgoing_goods_check c where "
                        + "c.tenant_id=? and c.workspace_id=? and c.fulfillment_id=? and c.physical_allocation_id=? "
                        + "and c.physical_allocation_version=? and c.matches=false and not exists ("
                        + "select 1 from logistics.fulfillment_outgoing_discrepancy_resolution r "
                        + "where r.tenant_id=c.tenant_id and r.workspace_id=c.workspace_id "
                        + "and r.discrepancy_check_id=c.id)) order by checked_at desc,id desc limit 1",
                (rs, row) -> rs.getObject("id", UUID.class), request.tenantId(), request.workspaceId(),
                request.fulfillmentId(), request.expectedVersion(), request.physicalAllocationId(),
                request.physicalAllocationVersion(), request.tenantId(), request.workspaceId(),
                request.fulfillmentId(), request.physicalAllocationId(), request.physicalAllocationVersion())
                .stream().findFirst().orElse(null);
        if (!Objects.equals(currentCheckId, request.outgoingGoodsCheckId())) {
            throw error("DISPATCH_SNAPSHOT_CONCURRENCY_CONFLICT");
        }
        if (request.outgoingGoodsCheckId() == null) throw error("FULFILLMENT_OUTGOING_CHECK_REQUIRED");
        if (request.driverAssignmentId() == null && request.driverAssignmentVersion() >= 0) {
            throw error("FULFILLMENT_DRIVER_ASSIGNMENT_STALE");
        }
        Instant now = Objects.requireNonNull(request.now(), "now");
        if (jdbc.update("update logistics.fulfillment_line set dispatched_quantity=staged_quantity where tenant_id=? and workspace_id=? and fulfillment_id=? and staged_quantity>0",
                request.tenantId(), request.workspaceId(), request.fulfillmentId()) == 0) throw error("FULFILLMENT_NOT_STAGED");
        if (jdbc.update("update logistics.fulfillment set status='HANDED_OVER',dispatched_at=?,updated_at=?,version=version+1 where tenant_id=? and workspace_id=? and id=? and version=?",
                Timestamp.from(now), Timestamp.from(now), request.tenantId(), request.workspaceId(), request.fulfillmentId(), request.expectedVersion()) != 1) {
            throw error("CONCURRENCY_CONFLICT");
        }
        UUID deliveryId = materializeDispatchedDelivery(request.tenantId(), request.workspaceId(), current,
                request.fulfillmentId(), now);
        if (assignment != null) {
            if (groupedLoad) {
                requireExistingLoadDriverAssignment(request.tenantId(), request.workspaceId(), deliveryId, assignment);
            } else {
                jdbc.update("insert into logistics.delivery_assignment(id,tenant_id,workspace_id,delivery_id,responsible_membership_id,operator_id,assigned_at,actor_membership_id,fulfillment_driver_assignment_id) values (?,?,?,?,?,?,?,?,?)",
                        UUID.randomUUID(), request.tenantId(), request.workspaceId(), deliveryId,
                        assignment.responsibleMembershipId(), assignment.responsibleUserId(),
                        Timestamp.from(assignment.assignedAt()), assignment.actorMembershipId(), assignment.id());
            }
        } else if (groupedLoad) {
            throw error("FULFILLMENT_DRIVER_ASSIGNMENT_REQUIRED");
        }
        jdbc.update("insert into logistics.fulfillment_handoff_evidence "
                        + "(id,tenant_id,workspace_id,fulfillment_id,delivery_id,fulfillment_version,"
                        + "warehouse_actor_membership_id,dispatch_actor_membership_id,driver_assignment_id,driver_membership_id,"
                        + "physical_allocation_id,physical_allocation_version,outgoing_goods_check_id,"
                        + "idempotency_key,request_hash,occurred_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID(), request.tenantId(), request.workspaceId(), request.fulfillmentId(), deliveryId,
                request.expectedVersion() + 1, null, request.actorMembershipId(),
                assignment == null ? null : assignment.id(),
                assignment == null ? null : assignment.responsibleMembershipId(),
                request.physicalAllocationId(), request.physicalAllocationVersion(), request.outgoingGoodsCheckId(),
                request.idempotencyKey(), request.requestHash(), Timestamp.from(now));
        insertEvent(request.tenantId(), request.workspaceId(), request.fulfillmentId(), current.status(), "HANDED_OVER",
                "HAND_OVER", request.actorMembershipId(), "Fulfillment handed over to delivery", now);
        insertIdempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(), "HAND_OVER",
                request.idempotencyKey(), request.requestHash(), request.fulfillmentId(), now);
        return load(request.tenantId(), request.workspaceId(), request.fulfillmentId());
    }

    private UUID materializeDispatchedDelivery(UUID tenantId, UUID workspaceId, FulfillmentRow fulfillment,
                                               UUID fulfillmentId, Instant now) {
        List<DeliveryMaterialization> existing = jdbc.query("select id,status from logistics.delivery "
                        + "where tenant_id=? and workspace_id=? and fulfillment_id=? and continuation_id is null for update",
                (rs, row) -> new DeliveryMaterialization(rs.getObject("id", UUID.class), rs.getString("status")),
                tenantId, workspaceId, fulfillmentId);
        UUID deliveryId;
        if (existing.isEmpty()) {
            deliveryId = UUID.randomUUID();
            jdbc.update("insert into logistics.delivery(id,tenant_id,workspace_id,fulfillment_id,status,destination_snapshot,"
                            + "dispatched_at,created_at,updated_at,version) values (?,?,?,?, 'DISPATCHED',?,?,?, ?,0)",
                    deliveryId, tenantId, workspaceId, fulfillmentId, fulfillment.destinationSnapshot(),
                    Timestamp.from(now), Timestamp.from(now), Timestamp.from(now));
        } else {
            if (existing.size() != 1 || !"PLANNED".equals(existing.getFirst().status())) {
                throw error("DELIVERY_TRANSITION_INVALID");
            }
            deliveryId = existing.getFirst().id();
            if (jdbc.update("update logistics.delivery set status='DISPATCHED',dispatched_at=?,updated_at=?,version=version+1 "
                            + "where tenant_id=? and workspace_id=? and id=? and status='PLANNED'",
                    Timestamp.from(now), Timestamp.from(now), tenantId, workspaceId, deliveryId) != 1) {
                throw error("CONCURRENCY_CONFLICT");
            }
        }
        CustomerInstructionDeliveryProjection.copy(jdbc, tenantId, workspaceId, fulfillment.salesOrderId(), deliveryId, now);
        return deliveryId;
    }

    private boolean isGroupedLoad(UUID tenantId, UUID workspaceId, UUID fulfillmentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from logistics.delivery_load_stop "
                        + "where tenant_id=? and workspace_id=? and fulfillment_id=?)", Boolean.class,
                tenantId, workspaceId, fulfillmentId));
    }

    private boolean hasTransferredGroupedLoad(UUID tenantId, UUID workspaceId, UUID fulfillmentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from logistics.delivery_load_stop s "
                        + "join logistics.delivery_load l on l.tenant_id=s.tenant_id and l.workspace_id=s.workspace_id "
                        + "and l.id=s.load_id where s.tenant_id=? and s.workspace_id=? and s.fulfillment_id=? "
                        + "and l.status='RESPONSIBILITY_TRANSFERRED')", Boolean.class,
                tenantId, workspaceId, fulfillmentId));
    }

    private void requireExistingLoadDriverAssignment(UUID tenantId, UUID workspaceId, UUID deliveryId,
                                                    DriverAssignmentRow assignment) {
        Boolean matches = jdbc.queryForObject("select exists(select 1 from logistics.delivery_assignment "
                        + "where tenant_id=? and workspace_id=? and delivery_id=? and responsible_membership_id=? "
                        + "and fulfillment_driver_assignment_id=? and actor_membership_id=?)", Boolean.class,
                tenantId, workspaceId, deliveryId, assignment.responsibleMembershipId(), assignment.id(),
                assignment.actorMembershipId());
        if (!Boolean.TRUE.equals(matches)) throw error("FULFILLMENT_DRIVER_ASSIGNMENT_REQUIRED");
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<FulfillmentView> findHandOverReplay(UUID tenantId, UUID workspaceId, UUID actorMembershipId,
                                                        String idempotencyKey, String requestHash) {
        IdempotencyRow prior = idempotency(tenantId, workspaceId, actorMembershipId, "HAND_OVER", idempotencyKey);
        if (prior == null) return Optional.empty();
        ensureHash(prior.requestHash(), requestHash);
        return Optional.of(load(tenantId, workspaceId, prior.resourceId()));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<HandoffEvidence> findHandoffEvidence(UUID tenantId, UUID workspaceId, UUID fulfillmentId) {
        HandoffEvidenceRow row = jdbc.query("select id,fulfillment_version,delivery_id,"
                        + "warehouse_actor_membership_id,dispatch_actor_membership_id,driver_assignment_id,driver_membership_id,"
                        + "physical_allocation_id,physical_allocation_version,outgoing_goods_check_id,occurred_at "
                        + "from logistics.fulfillment_handoff_evidence where tenant_id=? and workspace_id=? and fulfillment_id=?",
                (rs, index) -> new HandoffEvidenceRow(rs.getObject("id", UUID.class),
                        rs.getLong("fulfillment_version"), rs.getObject("delivery_id", UUID.class),
                        rs.getObject("warehouse_actor_membership_id", UUID.class),
                        rs.getObject("dispatch_actor_membership_id", UUID.class),
                        rs.getObject("driver_assignment_id", UUID.class),
                        rs.getObject("driver_membership_id", UUID.class),
                        rs.getObject("physical_allocation_id", UUID.class), rs.getLong("physical_allocation_version"),
                        rs.getObject("outgoing_goods_check_id", UUID.class), instant(rs, "occurred_at")),
                tenantId, workspaceId, fulfillmentId).stream().findFirst().orElse(null);
        if (row == null) return Optional.empty();
        FulfillmentView current = load(tenantId, workspaceId, fulfillmentId);
        boolean stillCurrent = current.version() == row.fulfillmentVersion()
                && row.deliveryId().equals(current.deliveryId());
        return Optional.of(new HandoffEvidence(row.id(), fulfillmentId, row.fulfillmentVersion(), row.deliveryId(),
                row.warehouseActorMembershipId(), row.dispatchActorMembershipId(),
                row.driverAssignmentId(), row.driverMembershipId(),
                row.physicalAllocationId(), row.physicalAllocationVersion(), row.outgoingGoodsCheckId(),
                row.occurredAt(), stillCurrent));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public FulfillmentDriverAssignmentView assignDriver(AssignDriverRequest request) {
        validateScope(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.idempotencyKey());
        if (request.requestHash() == null || !request.requestHash().matches("[0-9a-f]{64}")
                || request.responsibleMembershipId() == null || request.responsibleUserId() == null
                || request.responsibleDisplayName() == null || request.responsibleDisplayName().isBlank()
                || request.expectedFulfillmentVersion() < 0 || request.expectedPhysicalAllocationVersion() < 0
                || request.currentFulfillmentVersion() < 0 || request.currentPhysicalAllocationVersion() < 0
                || request.expectedPhysicalAllocationId() == null || request.currentPhysicalAllocationId() == null) {
            throw error("INVALID_REQUEST");
        }

        lockCommand(request.tenantId(), request.workspaceId(), request.actorMembershipId(),
                "DRIVER_ASSIGN", request.idempotencyKey());
        IdempotencyRow prior = idempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(),
                "DRIVER_ASSIGN", request.idempotencyKey());
        if (prior != null) {
            ensureHash(prior.requestHash(), request.requestHash());
            return findDriverAssignmentById(request.tenantId(), request.workspaceId(), prior.resourceId())
                    .orElseThrow(() -> error("FULFILLMENT_DRIVER_ASSIGNMENT_NOT_FOUND"));
        }

        FulfillmentRow current = lockFulfillment(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        DriverAssignmentRow existing = lockDriverAssignment(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        if (existing != null) {
            if (!existing.responsibleMembershipId().equals(request.responsibleMembershipId())
                    || existing.fulfillmentVersion() != request.expectedFulfillmentVersion()) {
                throw error("FULFILLMENT_DRIVER_ALREADY_ASSIGNED");
            }
            if (!existing.physicalAllocationId().equals(request.expectedPhysicalAllocationId())
                    || existing.physicalAllocationVersion() != request.expectedPhysicalAllocationVersion()) {
                throw error("PHYSICAL_ALLOCATION_CONCURRENCY_CONFLICT");
            }
            insertIdempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(),
                    "DRIVER_ASSIGN", request.idempotencyKey(), request.requestHash(), existing.id(), request.now());
            return findDriverAssignmentById(request.tenantId(), request.workspaceId(), existing.id())
                    .orElseThrow(() -> error("FULFILLMENT_DRIVER_ASSIGNMENT_NOT_FOUND"));
        }
        if (!request.currentReadiness() || !"READY_FOR_DISPATCH".equals(request.currentFulfillmentStatus())) {
            throw error("FULFILLMENT_NOT_READY_FOR_DISPATCH");
        }
        if (current.version() != request.expectedFulfillmentVersion()
                || current.version() != request.currentFulfillmentVersion()) {
            throw error("FULFILLMENT_CONCURRENCY_CONFLICT");
        }
        if (!"READY_FOR_DISPATCH".equals(current.status())) throw error("FULFILLMENT_NOT_READY_FOR_DISPATCH");
        if (!current.physicalAllocationId().equals(request.expectedPhysicalAllocationId())
                || !current.physicalAllocationId().equals(request.currentPhysicalAllocationId())
                || request.expectedPhysicalAllocationVersion() != request.currentPhysicalAllocationVersion()) {
            throw error("PHYSICAL_ALLOCATION_CONCURRENCY_CONFLICT");
        }

        Instant now = Objects.requireNonNull(request.now(), "now");
        UUID assignmentId = UUID.randomUUID();
        jdbc.update("insert into logistics.fulfillment_driver_assignment(id,tenant_id,workspace_id,fulfillment_id,physical_allocation_id,fulfillment_version,physical_allocation_version,responsible_membership_id,responsible_user_id,responsible_display_name_snapshot,actor_membership_id,assigned_at) values (?,?,?,?,?,?,?,?,?,?,?,?)",
                assignmentId, request.tenantId(), request.workspaceId(), request.fulfillmentId(),
                request.currentPhysicalAllocationId(), current.version(), request.currentPhysicalAllocationVersion(),
                request.responsibleMembershipId(), request.responsibleUserId(), request.responsibleDisplayName().trim(),
                request.actorMembershipId(), Timestamp.from(now));
        if (jdbc.update("update logistics.fulfillment set updated_at=?,version=version+1 where tenant_id=? and workspace_id=? and id=? and version=?",
                Timestamp.from(now), request.tenantId(), request.workspaceId(), request.fulfillmentId(), current.version()) != 1) {
            throw error("FULFILLMENT_CONCURRENCY_CONFLICT");
        }
        insertEvent(request.tenantId(), request.workspaceId(), request.fulfillmentId(), current.status(), current.status(),
                "DRIVER_ASSIGNED", request.actorMembershipId(), "Driver assigned to prepared Fulfillment", now);
        insertIdempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(),
                "DRIVER_ASSIGN", request.idempotencyKey(), request.requestHash(), assignmentId, now);
        return findDriverAssignmentById(request.tenantId(), request.workspaceId(), assignmentId)
                .orElseThrow(() -> error("FULFILLMENT_DRIVER_ASSIGNMENT_NOT_FOUND"));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public FulfillmentDriverAssignmentView changeDispatchPlan(DispatchPlanChangeRequest request) {
        validateScope(request.tenantId(), request.workspaceId(), request.actorMembershipId(), request.idempotencyKey());
        if (request.requestHash() == null || !request.requestHash().matches("[0-9a-f]{64}")
                || request.expectedAssignmentId() == null || request.expectedPhysicalAllocationId() == null
                || request.currentPhysicalAllocationId() == null || request.responsibleMembershipId() == null
                || request.responsibleUserId() == null || request.responsibleDisplayName() == null
                || request.responsibleDisplayName().isBlank() || request.expectedFulfillmentVersion() < 0
                || request.expectedAssignmentVersion() < 0 || request.expectedPhysicalAllocationVersion() < 0
                || request.currentFulfillmentVersion() < 0 || request.currentPhysicalAllocationVersion() < 0) {
            throw error("INVALID_REQUEST");
        }

        lockCommand(request.tenantId(), request.workspaceId(), request.actorMembershipId(),
                "DISPATCH_PLAN_CHANGE", request.idempotencyKey());
        IdempotencyRow prior = idempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(),
                "DISPATCH_PLAN_CHANGE", request.idempotencyKey());
        if (prior != null) {
            ensureHash(prior.requestHash(), request.requestHash());
            return findDriverAssignmentById(request.tenantId(), request.workspaceId(), prior.resourceId())
                    .orElseThrow(() -> error("FULFILLMENT_DRIVER_ASSIGNMENT_NOT_FOUND"));
        }

        FulfillmentRow current = lockFulfillment(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        DriverAssignmentRow existing = lockDriverAssignment(request.tenantId(), request.workspaceId(), request.fulfillmentId());
        if (existing == null) throw error("FULFILLMENT_DRIVER_ASSIGNMENT_REQUIRED");
        if (current.version() != request.expectedFulfillmentVersion()
                || current.version() != request.currentFulfillmentVersion()
                || existing.fulfillmentVersion() + 1 != request.expectedAssignmentVersion()
                || !existing.id().equals(request.expectedAssignmentId())
                || request.expectedAssignmentVersion() != request.expectedFulfillmentVersion()) {
            throw error("FULFILLMENT_CONCURRENCY_CONFLICT");
        }
        if (!request.currentReadiness() || !"READY_FOR_DISPATCH".equals(request.currentFulfillmentStatus())
                || !"READY_FOR_DISPATCH".equals(current.status())) {
            throw error("FULFILLMENT_NOT_READY_FOR_DISPATCH");
        }
        if (!Objects.equals(current.physicalAllocationId(), request.expectedPhysicalAllocationId())
                || !Objects.equals(current.physicalAllocationId(), request.currentPhysicalAllocationId())
                || !Objects.equals(existing.physicalAllocationId(), request.expectedPhysicalAllocationId())
                || existing.physicalAllocationVersion() != request.expectedPhysicalAllocationVersion()
                || request.expectedPhysicalAllocationVersion() != request.currentPhysicalAllocationVersion()) {
            throw error("PHYSICAL_ALLOCATION_CONCURRENCY_CONFLICT");
        }
        if (existing.responsibleMembershipId().equals(request.responsibleMembershipId())
                && Objects.equals(existing.plannedDispatchAt(), request.plannedDispatchAt())) {
            throw error("INVALID_REQUEST");
        }

        Instant now = Objects.requireNonNull(request.now(), "now");
        UUID assignmentId = UUID.randomUUID();
        jdbc.update("insert into logistics.fulfillment_driver_assignment"
                        + "(id,tenant_id,workspace_id,fulfillment_id,physical_allocation_id,fulfillment_version,"
                        + "physical_allocation_version,responsible_membership_id,responsible_user_id,"
                        + "responsible_display_name_snapshot,actor_membership_id,assigned_at,planned_dispatch_at) "
                        + "values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                assignmentId, request.tenantId(), request.workspaceId(), request.fulfillmentId(),
                request.currentPhysicalAllocationId(), current.version(), request.currentPhysicalAllocationVersion(),
                request.responsibleMembershipId(), request.responsibleUserId(), request.responsibleDisplayName().trim(),
                request.actorMembershipId(), Timestamp.from(now),
                request.plannedDispatchAt() == null ? null : Timestamp.from(request.plannedDispatchAt()));
        if (jdbc.update("update logistics.fulfillment set updated_at=?,version=version+1 "
                        + "where tenant_id=? and workspace_id=? and id=? and version=?",
                Timestamp.from(now), request.tenantId(), request.workspaceId(), request.fulfillmentId(), current.version()) != 1) {
            throw error("FULFILLMENT_CONCURRENCY_CONFLICT");
        }
        insertEvent(request.tenantId(), request.workspaceId(), request.fulfillmentId(), current.status(), current.status(),
                "DISPATCH_PLAN_CHANGED", request.actorMembershipId(),
                "Driver responsibility or planned dispatch time changed", now);
        insertIdempotency(request.tenantId(), request.workspaceId(), request.actorMembershipId(),
                "DISPATCH_PLAN_CHANGE", request.idempotencyKey(), request.requestHash(), assignmentId, now);
        return findDriverAssignmentById(request.tenantId(), request.workspaceId(), assignmentId)
                .orElseThrow(() -> error("FULFILLMENT_DRIVER_ASSIGNMENT_NOT_FOUND"));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<FulfillmentDriverAssignmentView> findDriverAssignment(UUID tenantId, UUID workspaceId,
                                                                           UUID fulfillmentId) {
        return jdbc.query("select a.id,a.fulfillment_id,a.fulfillment_version+1 fulfillment_version,"
                        + "a.physical_allocation_id,a.physical_allocation_version,a.responsible_membership_id,"
                        + "a.responsible_display_name_snapshot,a.actor_membership_id,a.assigned_at,a.planned_dispatch_at,"
                        + "d.id delivery_id,(f.version=a.fulfillment_version+1) is_current "
                        + "from logistics.fulfillment_driver_assignment a join logistics.fulfillment f "
                        + "on f.tenant_id=a.tenant_id and f.workspace_id=a.workspace_id and f.id=a.fulfillment_id "
                        + "left join logistics.delivery_assignment da on da.tenant_id=a.tenant_id "
                        + "and da.workspace_id=a.workspace_id and da.fulfillment_driver_assignment_id=a.id "
                        + "left join logistics.delivery d on d.tenant_id=da.tenant_id and d.workspace_id=da.workspace_id "
                        + "and d.id=da.delivery_id where a.tenant_id=? and a.workspace_id=? and a.fulfillment_id=? "
                        + "order by a.fulfillment_version desc,a.assigned_at desc,a.id desc limit 1",
                (rs, row) -> driverAssignmentView(rs), tenantId, workspaceId, fulfillmentId)
                .stream().findFirst();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<FulfillmentDriverAssignmentView> findDriverAssignmentById(UUID tenantId, UUID workspaceId,
                                                                               UUID assignmentId) {
        return jdbc.query("select a.id,a.fulfillment_id,a.fulfillment_version+1 fulfillment_version,"
                        + "a.physical_allocation_id,a.physical_allocation_version,a.responsible_membership_id,"
                        + "a.responsible_display_name_snapshot,a.actor_membership_id,a.assigned_at,a.planned_dispatch_at,"
                        + "d.id delivery_id,(f.version=a.fulfillment_version+1) is_current "
                        + "from logistics.fulfillment_driver_assignment a join logistics.fulfillment f "
                        + "on f.tenant_id=a.tenant_id and f.workspace_id=a.workspace_id and f.id=a.fulfillment_id "
                        + "left join logistics.delivery_assignment da on da.tenant_id=a.tenant_id "
                        + "and da.workspace_id=a.workspace_id and da.fulfillment_driver_assignment_id=a.id "
                        + "left join logistics.delivery d on d.tenant_id=da.tenant_id and d.workspace_id=da.workspace_id "
                        + "and d.id=da.delivery_id where a.tenant_id=? and a.workspace_id=? and a.id=?",
                (rs, row) -> driverAssignmentView(rs), tenantId, workspaceId, assignmentId)
                .stream().findFirst();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<FulfillmentDriverAssignmentView> findDriverAssignmentHistory(UUID tenantId, UUID workspaceId,
                                                                              UUID fulfillmentId) {
        return jdbc.query("select a.id,a.fulfillment_id,a.fulfillment_version+1 fulfillment_version,"
                        + "a.physical_allocation_id,a.physical_allocation_version,a.responsible_membership_id,"
                        + "a.responsible_display_name_snapshot,a.actor_membership_id,a.assigned_at,a.planned_dispatch_at,"
                        + "d.id delivery_id,(f.version=a.fulfillment_version+1) is_current "
                        + "from logistics.fulfillment_driver_assignment a join logistics.fulfillment f "
                        + "on f.tenant_id=a.tenant_id and f.workspace_id=a.workspace_id and f.id=a.fulfillment_id "
                        + "left join logistics.delivery_assignment da on da.tenant_id=a.tenant_id "
                        + "and da.workspace_id=a.workspace_id and da.fulfillment_driver_assignment_id=a.id "
                        + "left join logistics.delivery d on d.tenant_id=da.tenant_id and d.workspace_id=da.workspace_id "
                        + "and d.id=da.delivery_id where a.tenant_id=? and a.workspace_id=? and a.fulfillment_id=? "
                        + "order by a.fulfillment_version,a.assigned_at,a.id",
                (rs, row) -> driverAssignmentView(rs), tenantId, workspaceId, fulfillmentId);
    }

    private DriverAssignmentRow lockDriverAssignment(UUID tenantId, UUID workspaceId, UUID fulfillmentId) {
        return jdbc.query("select id,fulfillment_version,physical_allocation_id,physical_allocation_version,responsible_membership_id,responsible_user_id,responsible_display_name_snapshot,actor_membership_id,assigned_at,planned_dispatch_at from logistics.fulfillment_driver_assignment where tenant_id=? and workspace_id=? and fulfillment_id=? order by fulfillment_version desc,id desc limit 1 for update",
                (rs, row) -> new DriverAssignmentRow(rs.getObject("id", UUID.class), rs.getLong("fulfillment_version"),
                        rs.getObject("physical_allocation_id", UUID.class), rs.getLong("physical_allocation_version"),
                        rs.getObject("responsible_membership_id", UUID.class), rs.getObject("responsible_user_id", UUID.class),
                        rs.getString("responsible_display_name_snapshot"), rs.getObject("actor_membership_id", UUID.class),
                        instant(rs, "assigned_at"), instant(rs, "planned_dispatch_at")), tenantId, workspaceId, fulfillmentId)
                .stream().findFirst().orElse(null);
    }

    private static FulfillmentDriverAssignmentView driverAssignmentView(java.sql.ResultSet rs)
            throws java.sql.SQLException {
        return new FulfillmentDriverAssignmentView(rs.getObject("id", UUID.class),
                rs.getObject("fulfillment_id", UUID.class), rs.getLong("fulfillment_version"),
                rs.getObject("physical_allocation_id", UUID.class), rs.getLong("physical_allocation_version"),
                rs.getObject("responsible_membership_id", UUID.class), rs.getString("responsible_display_name_snapshot"),
                rs.getObject("actor_membership_id", UUID.class), instant(rs, "assigned_at"),
                instant(rs, "planned_dispatch_at"), rs.getObject("delivery_id", UUID.class), rs.getBoolean("is_current"));
    }

    private FulfillmentView load(UUID tenantId, UUID workspaceId, UUID fulfillmentId) {
        FulfillmentRow header = jdbc.query("select f.id,f.sales_order_id,f.physical_allocation_id,f.status,f.destination_snapshot,f.version,f.created_at,f.updated_at,d.id delivery_id,d.status delivery_status,d.version delivery_version from logistics.fulfillment f left join logistics.delivery d on d.tenant_id=f.tenant_id and d.workspace_id=f.workspace_id and d.fulfillment_id=f.id and d.continuation_id is null where f.tenant_id=? and f.workspace_id=? and f.id=?",
                (rs, row) -> new FulfillmentRow(rs.getObject("id", UUID.class), rs.getObject("sales_order_id", UUID.class),
                        rs.getObject("physical_allocation_id", UUID.class), rs.getString("status"), rs.getString("destination_snapshot"),
                        rs.getLong("version"), instant(rs, "created_at"), instant(rs, "updated_at"),
                        rs.getObject("delivery_id", UUID.class), rs.getString("delivery_status"),
                        number(rs, "delivery_version")), tenantId, workspaceId, fulfillmentId)
                .stream().findFirst().orElseThrow(() -> error("FULFILLMENT_NOT_FOUND"));
        List<LineView> lines = jdbc.query("select id,sku_id,catalog_item_id,ordered_quantity,backed_quantity,allocated_quantity,picked_quantity,packed_quantity,staged_quantity,dispatched_quantity,delivered_quantity,rejected_quantity,cancelled_quantity,unfulfilled_quantity,greatest(ordered_quantity-unfulfilled_quantity-delivered_quantity-rejected_quantity-cancelled_quantity,0) remaining_quantity,unit from logistics.fulfillment_line where tenant_id=? and workspace_id=? and fulfillment_id=? order by id",
                (rs, row) -> new LineView(rs.getObject("id", UUID.class), rs.getObject("sku_id", UUID.class), rs.getString("catalog_item_id"),
                        rs.getBigDecimal("ordered_quantity"), rs.getBigDecimal("backed_quantity"), rs.getBigDecimal("allocated_quantity"),
                        rs.getBigDecimal("picked_quantity"), rs.getBigDecimal("packed_quantity"), rs.getBigDecimal("staged_quantity"),
                        rs.getBigDecimal("dispatched_quantity"), rs.getBigDecimal("delivered_quantity"), rs.getBigDecimal("rejected_quantity"),
                        rs.getBigDecimal("cancelled_quantity"), rs.getBigDecimal("unfulfilled_quantity"),
                        rs.getBigDecimal("remaining_quantity"), rs.getString("unit")),
                tenantId, workspaceId, fulfillmentId);
        return new FulfillmentView(header.id(), header.salesOrderId(), header.physicalAllocationId(), header.status(),
                header.destinationSnapshot(), header.version(), header.createdAt(), header.updatedAt(), header.deliveryId(),
                header.deliveryStatus(), header.deliveryVersion(), lines);
    }

    private FulfillmentRow lockFulfillment(UUID tenantId, UUID workspaceId, UUID id) {
        return jdbc.query("select id,sales_order_id,physical_allocation_id,status,destination_snapshot,version,created_at,updated_at from logistics.fulfillment where tenant_id=? and workspace_id=? and id=? for update",
                (rs, row) -> new FulfillmentRow(rs.getObject("id", UUID.class), rs.getObject("sales_order_id", UUID.class),
                        rs.getObject("physical_allocation_id", UUID.class), rs.getString("status"), rs.getString("destination_snapshot"),
                        rs.getLong("version"), instant(rs, "created_at"), instant(rs, "updated_at")), tenantId, workspaceId, id)
                .stream().findFirst().orElseThrow(() -> error("FULFILLMENT_NOT_FOUND"));
    }

    private List<FulfillmentLineRow> lockLines(UUID tenantId, UUID workspaceId, UUID fulfillmentId) {
        return jdbc.query("select id,sku_id,allocated_quantity,picked_quantity,unfulfilled_quantity,unit from logistics.fulfillment_line where tenant_id=? and workspace_id=? and fulfillment_id=? order by id for update",
                (rs, row) -> new FulfillmentLineRow(rs.getObject("id", UUID.class), rs.getObject("sku_id", UUID.class),
                        rs.getBigDecimal("allocated_quantity"), rs.getBigDecimal("picked_quantity"),
                        rs.getBigDecimal("unfulfilled_quantity"), rs.getString("unit")), tenantId, workspaceId, fulfillmentId);
    }

    private void insertEvent(UUID tenantId, UUID workspaceId, UUID fulfillmentId, String from, String to,
                             String eventType, UUID actor, String reason, Instant occurredAt) {
        jdbc.update("insert into logistics.fulfillment_event(id,tenant_id,workspace_id,fulfillment_id,event_type,from_status,to_status,actor_membership_id,reason,occurred_at) values (?,?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID(), tenantId, workspaceId, fulfillmentId, eventType, from, to, actor, bounded(reason), Timestamp.from(occurredAt));
    }

    private static void requireTransition(String current, String target) {
        boolean allowed = switch (target) {
            case "PICKING" -> "ALLOCATED".equals(current) || "HOLD".equals(current);
            case "PACKED" -> "PICKED".equals(current);
            case "STAGED" -> "PACKED".equals(current);
            case "READY_FOR_DISPATCH" -> "STAGED".equals(current);
            case "HANDED_OVER" -> "READY_FOR_DISPATCH".equals(current);
            case "HOLD" -> !SetOfTerminal.contains(current);
            case "CANCELLED" -> !SetOfTerminal.contains(current) && !"HANDED_OVER".equals(current);
            default -> false;
        };
        if (!allowed) throw error("FULFILLMENT_TRANSITION_INVALID");
    }

    @Override
    public List<ContinuationDeliveryModels.View> findContinuations(UUID tenantId, UUID workspaceId, UUID fulfillmentId) {
        return findContinuations(tenantId, workspaceId, fulfillmentId, null);
    }

    private List<ContinuationDeliveryModels.View> findContinuations(UUID tenantId, UUID workspaceId,
                                                                    UUID fulfillmentId, UUID continuationId) {
        List<Object> scope = new ArrayList<>(List.of(tenantId, workspaceId, fulfillmentId));
        String selection = "";
        if (continuationId != null) {
            selection = " and c.id=?";
            scope.add(continuationId);
        }
        Map<ContinuationHeader, List<ContinuationDeliveryModels.Line>> rows = new LinkedHashMap<>();
        jdbc.query("""
                select c.id,c.parent_delivery_id,child.id child_id,c.status,child.status delivery_status,
                       c.version,child.scheduled_at,l.fulfillment_line_id,l.sku_id,l.quantity,l.unit
                from logistics.continuation_delivery c
                join logistics.delivery parent on parent.tenant_id=c.tenant_id and parent.workspace_id=c.workspace_id
                    and parent.id=c.parent_delivery_id
                left join logistics.delivery child on child.tenant_id=c.tenant_id and child.workspace_id=c.workspace_id
                    and child.continuation_id=c.id and child.fulfillment_id=parent.fulfillment_id
                join logistics.continuation_delivery_line l on l.tenant_id=c.tenant_id and l.workspace_id=c.workspace_id
                    and l.continuation_delivery_id=c.id
                where c.tenant_id=? and c.workspace_id=? and parent.fulfillment_id=? and parent.status='PARTIAL'
                """ + selection + " order by c.created_at,c.id,l.fulfillment_line_id", rs -> {
            ContinuationHeader header = new ContinuationHeader(rs.getObject("id", UUID.class),
                    rs.getObject("parent_delivery_id", UUID.class), rs.getObject("child_id", UUID.class),
                    rs.getString("status"), rs.getString("delivery_status"), rs.getLong("version"),
                    instant(rs, "scheduled_at"));
            rows.computeIfAbsent(header, key -> new ArrayList<>()).add(new ContinuationDeliveryModels.Line(
                    rs.getObject("fulfillment_line_id", UUID.class), rs.getObject("sku_id", UUID.class),
                    rs.getBigDecimal("quantity"), rs.getString("unit")));
        }, scope.toArray());
        return rows.entrySet().stream().map(row -> {
            ContinuationHeader header = row.getKey();
            return new ContinuationDeliveryModels.View(header.id(), header.parentDeliveryId(), header.childId(),
                    header.status(), header.deliveryStatus(), header.version(), header.scheduledAt(),
                    List.copyOf(row.getValue()));
        }).toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ContinuationDeliveryModels.View dispatchContinuation(ContinuationDispatchRequest request) {
        UUID tenantId = request.tenantId();
        UUID workspaceId = request.workspaceId();
        UUID actor = request.actorMembershipId();
        UUID continuationId = request.continuationId();
        String operation = "CONTINUATION_DISPATCH";
        validateScope(tenantId, workspaceId, actor, request.idempotencyKey());
        lockCommand(tenantId, workspaceId, actor, operation, request.idempotencyKey());
        IdempotencyRow prior = idempotency(tenantId, workspaceId, actor, operation, request.idempotencyKey());
        if (prior == null) {
            dispatchOpenContinuation(request);
            insertIdempotency(tenantId, workspaceId, actor, operation, request.idempotencyKey(),
                    request.requestHash(), continuationId, request.now());
        } else {
            ensureHash(prior.requestHash(), request.requestHash());
        }
        return findContinuations(tenantId, workspaceId, request.fulfillmentId(), continuationId)
                .stream().findFirst().orElseThrow(() -> error("DELIVERY_NOT_FOUND"));
    }

    private void dispatchOpenContinuation(ContinuationDispatchRequest request) {
        UUID tenantId = request.tenantId();
        UUID workspaceId = request.workspaceId();
        UUID continuationId = request.continuationId();
        ContinuationDispatchRow row = jdbc.query("""
                select c.status,c.version,c.sales_order_id,parent.status parent_status,parent.destination_snapshot,
                       child.id child_id
                from logistics.continuation_delivery c
                join logistics.delivery parent on parent.tenant_id=c.tenant_id and parent.workspace_id=c.workspace_id
                    and parent.id=c.parent_delivery_id
                join logistics.fulfillment f on f.tenant_id=parent.tenant_id and f.workspace_id=parent.workspace_id
                    and f.id=parent.fulfillment_id and f.sales_order_id=c.sales_order_id
                left join logistics.delivery child on child.tenant_id=c.tenant_id and child.workspace_id=c.workspace_id
                    and child.continuation_id=c.id and child.fulfillment_id=f.id
                where c.tenant_id=? and c.workspace_id=? and c.id=? and f.id=?
                for update of c
                """, (rs, index) -> new ContinuationDispatchRow(rs.getString("status"), rs.getLong("version"),
                        rs.getObject("sales_order_id", UUID.class), rs.getString("parent_status"),
                        rs.getString("destination_snapshot"), rs.getObject("child_id", UUID.class)),
                tenantId, workspaceId, continuationId, request.fulfillmentId()).stream().findFirst()
                .orElseThrow(() -> error("DELIVERY_NOT_FOUND"));
        if (row.version() != request.expectedVersion()) throw error("CONCURRENCY_CONFLICT");
        if (!"OPEN".equals(row.status()) || !"PARTIAL".equals(row.parentStatus())) {
            throw error("DELIVERY_TRANSITION_INVALID");
        }
        Timestamp now = Timestamp.from(request.now());
        Timestamp scheduledAt = Timestamp.from(request.scheduledAt());
        UUID childId = row.childId();
        if (childId == null) {
            childId = UUID.randomUUID();
            jdbc.update("""
                    insert into logistics.delivery(id,tenant_id,workspace_id,fulfillment_id,continuation_id,status,
                        destination_snapshot,scheduled_at,dispatched_at,created_at,updated_at,version)
                    values (?,?,?,?,?,'DISPATCHED',?,?,?,?,?,0)
                    """, childId, tenantId, workspaceId, request.fulfillmentId(), continuationId,
                    row.destination(), scheduledAt, now, now, now);
            CustomerInstructionDeliveryProjection.copy(jdbc, tenantId, workspaceId, row.salesOrderId(), childId, request.now());
        } else if (jdbc.update("""
                update logistics.delivery set status='DISPATCHED',scheduled_at=?,dispatched_at=?,updated_at=?,version=version+1
                where tenant_id=? and workspace_id=? and id=? and status='PLANNED'
                """, scheduledAt, now, now, tenantId, workspaceId, childId) != 1) {
            throw error("DELIVERY_TRANSITION_INVALID");
        }
        jdbc.update("""
                insert into logistics.delivery_assignment(id,tenant_id,workspace_id,delivery_id,
                    responsible_membership_id,operator_id,assigned_at,actor_membership_id)
                values (?,?,?,?,?,?,?,?)
                """, UUID.randomUUID(), tenantId, workspaceId, childId, request.responsibleMembershipId(),
                request.responsibleUserId(), now, request.actorMembershipId());
        jdbc.update("""
                insert into logistics.delivery_event(id,tenant_id,workspace_id,delivery_id,event_type,
                    actor_membership_id,occurred_at)
                values (?,?,?,?,'CONTINUATION_DISPATCHED',?,?)
                """, UUID.randomUUID(), tenantId, workspaceId, childId, request.actorMembershipId(), now);
        jdbc.update("""
                update logistics.continuation_delivery set status='DISPATCHED',updated_at=?,version=version+1
                where tenant_id=? and workspace_id=? and id=?
                """, now, tenantId, workspaceId, continuationId);
    }

    private IdempotencyRow idempotency(UUID tenantId, UUID workspaceId, UUID actor, String operation, String key) {
        return jdbc.query("select request_hash,resource_id from logistics.fulfillment_command_idempotency where tenant_id=? and workspace_id=? and actor_membership_id=? and operation=? and idempotency_key=? for update",
                (rs, row) -> new IdempotencyRow(rs.getString("request_hash"), rs.getObject("resource_id", UUID.class)),
                tenantId, workspaceId, actor, operation, key).stream().findFirst().orElse(null);
    }

    private void insertIdempotency(UUID tenantId, UUID workspaceId, UUID actor, String operation, String key,
                                   String hash, UUID resourceId, Instant now) {
        jdbc.update("insert into logistics.fulfillment_command_idempotency(tenant_id,workspace_id,actor_membership_id,operation,idempotency_key,request_hash,resource_id,created_at) values (?,?,?,?,?,?,?,?)",
                tenantId, workspaceId, actor, operation, key, hash, resourceId, Timestamp.from(now));
    }

    private void lockCommand(UUID tenantId, UUID workspaceId, UUID actor, String operation, String key) {
        jdbc.query("select pg_advisory_xact_lock(hashtextextended(?,0))", (org.springframework.jdbc.core.ResultSetExtractor<Void>) rs -> null,
                tenantId + "|" + workspaceId + "|fulfillment|" + actor + "|" + operation + "|" + key);
    }

    private static void validateScope(UUID tenantId, UUID workspaceId, UUID actor, String key) {
        if (tenantId == null || workspaceId == null || actor == null || key == null || key.isBlank()) throw error("INVALID_REQUEST");
    }

    private static void validateLine(CreateLine line) {
        if (line == null || line.id() == null || line.skuId() == null || line.catalogItemId() == null || line.catalogItemId().isBlank()
                || line.orderedQuantity() == null || line.orderedQuantity().signum() <= 0 || line.backedQuantity() == null
                || line.allocatedQuantity() == null || line.backedQuantity().compareTo(line.orderedQuantity()) > 0
                || line.allocatedQuantity().compareTo(line.backedQuantity()) > 0 || line.unit() == null || line.unit().isBlank()) {
            throw error("FULFILLMENT_LINE_INVALID");
        }
    }

    private static void ensureHash(String expected, String actual) {
        if (!Objects.equals(expected, actual)) throw error("IDEMPOTENCY_PAYLOAD_CONFLICT");
    }

    private static String bounded(String value) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.trim();
        return trimmed.length() <= 2000 ? trimmed : trimmed.substring(0, 2000);
    }

    private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static long number(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Number value = (Number) rs.getObject(column);
        return value == null ? -1L : value.longValue();
    }

    private static FulfillmentOperationException error(String code) {
        return new FulfillmentOperationException(code, code != null && code.endsWith("_NOT_FOUND"));
    }

    private static final java.util.Set<String> SetOfTerminal = java.util.Set.of("COMPLETED", "CANCELLED");

    private record IdempotencyRow(String requestHash, UUID resourceId) { }
    private record ContinuationHeader(UUID id, UUID parentDeliveryId, UUID childId, String status,
                                      String deliveryStatus, long version, Instant scheduledAt) { }
    private record ContinuationDispatchRow(String status, long version, UUID salesOrderId,
                                           String parentStatus, String destination, UUID childId) { }
    private record DriverAssignmentRow(UUID id, long fulfillmentVersion, UUID physicalAllocationId,
                                       long physicalAllocationVersion, UUID responsibleMembershipId,
                                       UUID responsibleUserId, String displayName, UUID actorMembershipId,
                                       Instant assignedAt, Instant plannedDispatchAt) { }
    private record HandoffEvidenceRow(UUID id, long fulfillmentVersion, UUID deliveryId,
                                      UUID warehouseActorMembershipId, UUID dispatchActorMembershipId,
                                      UUID driverAssignmentId,
                                      UUID driverMembershipId, UUID physicalAllocationId,
                                      long physicalAllocationVersion, UUID outgoingGoodsCheckId,
                                      Instant occurredAt) { }
    private record DeliveryMaterialization(UUID id, String status) { }
    private record FulfillmentLineRow(UUID id, UUID skuId, BigDecimal allocatedQuantity,
                                      BigDecimal pickedQuantity, BigDecimal unfulfilledQuantity, String unit) { }
    private record DiscrepancyRow(UUID id, BigDecimal quantity) { }
    private record FulfillmentRow(UUID id, UUID salesOrderId, UUID physicalAllocationId, String status,
                                  String destinationSnapshot, long version, Instant createdAt, Instant updatedAt,
                                  UUID deliveryId, String deliveryStatus, long deliveryVersion) {
        private FulfillmentRow(UUID id, UUID salesOrderId, UUID physicalAllocationId, String status,
                               String destinationSnapshot, long version, Instant createdAt, Instant updatedAt) {
            this(id, salesOrderId, physicalAllocationId, status, destinationSnapshot, version, createdAt, updatedAt,
                    null, null, -1L);
        }
    }
}
