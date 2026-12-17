package com.nexa.api.fulfillmentdelivery.application.service;

import com.nexa.api.businesstraceability.application.publicapi.BusinessTraceabilityCommands;
import com.nexa.api.fulfillmentdelivery.application.exception.FulfillmentOperationException;
import com.nexa.api.fulfillmentdelivery.application.model.ContinuationDeliveryModels;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentDriverAssignmentModels.AssignmentView;
import com.nexa.api.fulfillmentdelivery.application.port.FulfillmentPersistencePort;
import com.nexa.api.fulfillmentdelivery.application.port.FulfillmentPersistencePort.AssignDriverRequest;
import com.nexa.api.fulfillmentdelivery.application.port.FulfillmentPersistencePort.FulfillmentDriverAssignmentView;
import com.nexa.api.inventoryavailability.application.publicapi.PhysicalAllocationCommands;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.WorkforceDirectory;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.Permission;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.PermissionKey;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Current-authority command for assigning an eligible Logistics member to prepared Fulfillment work. */
@Service
@Profile("!test")
public class FulfillmentDriverAssignmentService implements com.nexa.api.fulfillmentdelivery.application.publicapi.FulfillmentDriverAssignmentOperations {
    private final DispatchReadinessService readiness;
    private final PhysicalAllocationCommands physicalAllocations;
    private final WorkforceDirectory workforce;
    private final FulfillmentPersistencePort fulfillments;
    private final BusinessTraceabilityCommands traceability;
    private final Clock clock;

    public FulfillmentDriverAssignmentService(DispatchReadinessService readiness,
                                              PhysicalAllocationCommands physicalAllocations,
                                              WorkforceDirectory workforce,
                                              FulfillmentPersistencePort fulfillments,
                                              BusinessTraceabilityCommands traceability,
                                              Clock clock) {
        this.readiness = Objects.requireNonNull(readiness, "Dispatch readiness is required");
        this.physicalAllocations = Objects.requireNonNull(physicalAllocations, "Physical allocation commands are required");
        this.workforce = Objects.requireNonNull(workforce, "Current Logistics workforce is required");
        this.fulfillments = Objects.requireNonNull(fulfillments, "Fulfillment persistence is required");
        this.traceability = Objects.requireNonNull(traceability, "Business traceability is required");
        this.clock = Objects.requireNonNull(clock, "Clock is required");
    }

    @Transactional
    public AssignmentView assign(CurrentAccessContext context, UUID fulfillmentId,
                                                  long expectedFulfillmentVersion, UUID expectedAllocationId,
                                                  long expectedAllocationVersion, UUID responsibleMembershipId,
                                                  String idempotencyKey) {
        context.requirePermission(PermissionKey.DISPATCH_ASSIGN);
        requireKey(idempotencyKey);
        if (fulfillmentId == null || expectedFulfillmentVersion < 0 || expectedAllocationId == null
                || expectedAllocationVersion < 0 || responsibleMembershipId == null) {
            throw invalid("INVALID_REQUEST");
        }

        UUID tenantId = context.tenantId().value();
        UUID workspaceId = context.workspaceId().value();
        UUID actorMembershipId = context.membershipId().value();
        physicalAllocations.lockForFulfillment(tenantId, workspaceId, fulfillmentId, actorMembershipId);

        // Both current warehouse grant and dispatch.read authority are checked before persistence replay.
        var current = readiness.readiness(context, fulfillmentId);
        WorkforceDirectory.LogisticsAssignee responsible = workforce.findLogisticsAssignees(tenantId, workspaceId)
                .stream().filter(candidate -> candidate.id().equals(responsibleMembershipId))
                .findFirst().orElseThrow(() -> invalid("RESPONSIBLE_MEMBERSHIP_INVALID"));

        Instant now = clock.instant();
        String requestHash = hash("fulfillment-driver-assignment-v1|" + fulfillmentId + "|"
                + expectedFulfillmentVersion + "|" + expectedAllocationId + "|" + expectedAllocationVersion
                + "|" + responsibleMembershipId);
        FulfillmentDriverAssignmentView result = fulfillments.assignDriver(new AssignDriverRequest(
                tenantId, workspaceId, fulfillmentId, expectedFulfillmentVersion, expectedAllocationId,
                expectedAllocationVersion, current.fulfillmentVersion(), current.fulfillmentStatus(), current.ready(),
                current.physicalAllocationId(), current.physicalAllocationVersion(), responsible.id(),
                responsible.userId(), responsible.displayName(), actorMembershipId, idempotencyKey,
                requestHash, now));
        trace(context, fulfillmentId, responsible.id(), idempotencyKey, now);
        return publicView(result);
    }

    @Transactional
    public AssignmentView changePlan(CurrentAccessContext context, UUID fulfillmentId,
                                                       long expectedFulfillmentVersion,
                                                       UUID expectedAssignmentId,
                                                       long expectedAssignmentVersion,
                                                       UUID expectedAllocationId,
                                                       long expectedAllocationVersion,
                                                       UUID requestedMembershipId,
                                                       Instant requestedDispatchAt,
                                                       String idempotencyKey) {
        if (requestedMembershipId == null && requestedDispatchAt == null) throw invalid("INVALID_REQUEST");
        if (requestedMembershipId != null) context.requirePermission(PermissionKey.DISPATCH_ASSIGN);
        if (requestedDispatchAt != null) context.requirePermission(PermissionKey.DISPATCH_SCHEDULE);
        requireKey(idempotencyKey);
        if (fulfillmentId == null || expectedFulfillmentVersion < 0 || expectedAssignmentId == null
                || expectedAssignmentVersion < 0 || expectedAllocationId == null || expectedAllocationVersion < 0) {
            throw invalid("INVALID_REQUEST");
        }

        UUID tenantId = context.tenantId().value();
        UUID workspaceId = context.workspaceId().value();
        UUID actorMembershipId = context.membershipId().value();
        physicalAllocations.lockForFulfillment(tenantId, workspaceId, fulfillmentId, actorMembershipId);

        // Recheck active warehouse grants and read permission before resolving a replay or current driver.
        var current = readiness.readiness(context, fulfillmentId);
        FulfillmentDriverAssignmentView baseline = fulfillments.findDriverAssignmentById(
                        tenantId, workspaceId, expectedAssignmentId)
                .filter(value -> value.fulfillmentId().equals(fulfillmentId))
                .orElseThrow(() -> invalid("FULFILLMENT_DRIVER_ASSIGNMENT_STALE"));
        UUID targetMembershipId = requestedMembershipId == null
                ? baseline.responsibleMembershipId() : requestedMembershipId;
        WorkforceDirectory.LogisticsAssignee responsible = workforce.findLogisticsAssignees(tenantId, workspaceId)
                .stream().filter(candidate -> candidate.id().equals(targetMembershipId))
                .findFirst().orElseThrow(() -> invalid("RESPONSIBLE_MEMBERSHIP_INVALID"));
        Instant targetDispatchAt = requestedDispatchAt == null
                ? baseline.plannedDispatchAt() : requestedDispatchAt;
        String requestHash = hash("fulfillment-dispatch-plan-change-v1|" + fulfillmentId + "|"
                + expectedFulfillmentVersion + "|" + expectedAssignmentId + "|" + expectedAssignmentVersion
                + "|" + expectedAllocationId + "|" + expectedAllocationVersion + "|"
                + Objects.toString(requestedMembershipId, "null") + "|"
                + Objects.toString(requestedDispatchAt, "null"));
        Instant changedAt = clock.instant();
        FulfillmentDriverAssignmentView result = fulfillments.changeDispatchPlan(
                new FulfillmentPersistencePort.DispatchPlanChangeRequest(
                        tenantId, workspaceId, fulfillmentId, expectedFulfillmentVersion,
                        expectedAssignmentId, expectedAssignmentVersion, expectedAllocationId,
                        expectedAllocationVersion, current.fulfillmentVersion(), current.fulfillmentStatus(),
                        current.ready(), current.physicalAllocationId(), current.physicalAllocationVersion(),
                        responsible.id(), responsible.userId(), responsible.displayName(), targetDispatchAt,
                        actorMembershipId, idempotencyKey, requestHash, changedAt));
        tracePlanChange(context, fulfillmentId, result.id(), responsible.id(), targetDispatchAt,
                idempotencyKey, changedAt);
        return publicView(result);
    }

    @Transactional(readOnly = true)
    public Optional<AssignmentView> current(CurrentAccessContext context, UUID fulfillmentId) {
        readiness.readiness(context, fulfillmentId);
        return fulfillments.findDriverAssignment(context.tenantId().value(), context.workspaceId().value(), fulfillmentId)
                .map(FulfillmentDriverAssignmentService::publicView);
    }

    @Transactional(readOnly = true)
    public List<AssignmentView> history(CurrentAccessContext context, UUID fulfillmentId) {
        readiness.readiness(context, fulfillmentId);
        return fulfillments.findDriverAssignmentHistory(
                context.tenantId().value(), context.workspaceId().value(), fulfillmentId).stream()
                .map(FulfillmentDriverAssignmentService::publicView).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<ContinuationDeliveryModels.View> continuations(CurrentAccessContext context, UUID fulfillmentId) {
        readiness.readiness(context, fulfillmentId);
        return fulfillments.findContinuations(context.tenantId().value(), context.workspaceId().value(), fulfillmentId);
    }

    @Override
    @Transactional
    public ContinuationDeliveryModels.View dispatchContinuation(CurrentAccessContext context, UUID fulfillmentId,
                                                                UUID continuationId, long expectedVersion,
                                                                UUID responsibleMembershipId, Instant scheduledAt,
                                                                String idempotencyKey) {
        context.requirePermission(PermissionKey.DISPATCH_ASSIGN);
        context.requirePermission(PermissionKey.DISPATCH_SCHEDULE);
        requireKey(idempotencyKey);
        if (fulfillmentId == null || continuationId == null || expectedVersion < 0
                || responsibleMembershipId == null || scheduledAt == null) {
            throw invalid("INVALID_REQUEST");
        }
        readiness.readiness(context, fulfillmentId);
        UUID tenantId = context.tenantId().value();
        UUID workspaceId = context.workspaceId().value();
        WorkforceDirectory.LogisticsAssignee responsible = workforce.findLogisticsAssignees(tenantId, workspaceId)
                .stream().filter(candidate -> candidate.id().equals(responsibleMembershipId))
                .findFirst().orElseThrow(() -> invalid("RESPONSIBLE_MEMBERSHIP_INVALID"));
        String requestHash = hash("continuation-dispatch-v1|" + fulfillmentId + "|" + continuationId
                + "|" + expectedVersion + "|" + responsibleMembershipId + "|" + scheduledAt);
        return fulfillments.dispatchContinuation(new FulfillmentPersistencePort.ContinuationDispatchRequest(
                tenantId, workspaceId, fulfillmentId, continuationId, expectedVersion, responsible.id(),
                responsible.userId(), context.membershipId().value(), scheduledAt, idempotencyKey.trim(),
                requestHash, clock.instant()));
    }

    private static AssignmentView publicView(FulfillmentDriverAssignmentView value) {
        return new AssignmentView(value.id(), value.fulfillmentId(), value.fulfillmentVersion(),
                value.physicalAllocationId(), value.physicalAllocationVersion(),
                value.responsibleMembershipId(), value.responsibleDisplayName(), value.actorMembershipId(),
                value.assignedAt(), value.plannedDispatchAt(), value.deliveryId(), value.current());
    }

    private void trace(CurrentAccessContext context, UUID fulfillmentId, UUID responsibleMembershipId,
                       String idempotencyKey, Instant now) {
        traceability.record(new BusinessTraceabilityCommands.TraceRequest(
                context.tenantId().value(), context.workspaceId().value(), context.membershipId().value(),
                "FULFILLMENT_DELIVERY", "FULFILLMENT_DRIVER_ASSIGNED", "Fulfillment", fulfillmentId,
                idempotencyKey, operationKey("trace-", idempotencyKey),
                Map.of("responsibleMembershipId", responsibleMembershipId), now));
    }

    private void tracePlanChange(CurrentAccessContext context, UUID fulfillmentId, UUID assignmentId,
                                 UUID responsibleMembershipId, Instant plannedDispatchAt,
                                 String idempotencyKey, Instant now) {
        traceability.record(new BusinessTraceabilityCommands.TraceRequest(
                context.tenantId().value(), context.workspaceId().value(), context.membershipId().value(),
                "FULFILLMENT_DELIVERY", "FULFILLMENT_DISPATCH_PLAN_CHANGED", "Fulfillment", fulfillmentId,
                idempotencyKey, operationKey("dispatch-plan-trace-", idempotencyKey),
                Map.of("assignmentId", assignmentId, "responsibleMembershipId", responsibleMembershipId,
                        "plannedDispatchAt", Objects.toString(plannedDispatchAt, "UNCHANGED")), now));
    }

    private static String operationKey(String prefix, String value) {
        return prefix + hash(value);
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required", exception);
        }
    }

    private static void requireKey(String key) {
        if (key == null || key.isBlank() || key.length() > 160) throw invalid("IDEMPOTENCY_KEY_REQUIRED");
    }

    private static FulfillmentOperationException invalid(String code) {
        return new FulfillmentOperationException(code, code != null && code.endsWith("_NOT_FOUND"));
    }
}
