package com.nexa.api.fulfillmentdelivery.presentation;

import com.nexa.api.fulfillmentdelivery.application.exception.FulfillmentOperationException;
import com.nexa.api.fulfillmentdelivery.application.model.ContinuationDeliveryModels;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentLifecycleModels;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentWorkListModels;
import com.nexa.api.fulfillmentdelivery.application.model.OutgoingGoodsCheckModels;
import com.nexa.api.fulfillmentdelivery.application.model.PhysicalAllocationModels;
import com.nexa.api.fulfillmentdelivery.application.port.FulfillmentDeliveryRequestRunner;
import com.nexa.api.fulfillmentdelivery.domain.model.delivery.DeliveryAttemptOutcome;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Canonical BC-06 command surface. Legacy dispatch endpoints remain in
 * {@link LogisticsController}; these resources expose the v0.15 fulfillment
 * and delivery model without changing the v0.14 contract.
 */
@RestController
@Profile("!test")
@RequestMapping("/api/v1")
@Tag(name = "Fulfillment & Delivery")
@SecurityRequirement(name = "bearerAuth")
public final class FulfillmentController {
    private static final String ACCESS = "com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext";

    private final FulfillmentDeliveryRequestRunner requests;

    public FulfillmentController(FulfillmentDeliveryRequestRunner requests) {
        this.requests = requests;
    }

    @GetMapping("/fulfillments")
    @Operation(operationId = "listPickingFulfillmentWork")
    public ResponseEntity<FulfillmentWorkListModels.Page> listPickingWork(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        FulfillmentWorkListModels.Page value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.workList().list(context, page, size));
        return ResponseEntity.ok(value);
    }

    @GetMapping("/fulfillments/{fulfillmentId}")
    @Operation(operationId = "getFulfillment")
    public ResponseEntity<FulfillmentModels.FulfillmentView> getFulfillment(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId) {
        FulfillmentModels.FulfillmentView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().get(context, fulfillmentId));
        return ResponseEntity.ok().eTag(etag(value.version())).body(value);
    }

    @GetMapping("/fulfillments/{fulfillmentId}/physical-allocation")
    @Operation(operationId = "getFulfillmentPhysicalAllocation")
    public ResponseEntity<PhysicalAllocationModels.PhysicalAllocationView> getPhysicalAllocation(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId) {
        PhysicalAllocationModels.PhysicalAllocationView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().getPhysicalAllocation(context, fulfillmentId));
        return ResponseEntity.ok().eTag(etag(value.version())).body(value);
    }

    @PostMapping("/sales-orders/{salesOrderId}/fulfillments")
    @Operation(operationId = "startFulfillment")
    public ResponseEntity<FulfillmentModels.FulfillmentView> startFulfillment(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID salesOrderId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        FulfillmentModels.FulfillmentView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().start(context, salesOrderId, version(ifMatch), idempotencyKey));
        return ResponseEntity.status(201).eTag(etag(value.version())).body(value);
    }

    @PostMapping("/fulfillments/{fulfillmentId}/picking-starts")
    @Operation(operationId = "startFulfillmentPicking")
    public ResponseEntity<FulfillmentModels.FulfillmentView> startPicking(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return fulfillmentMutation(requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().startPicking(context, fulfillmentId, version(ifMatch), idempotencyKey)));
    }

    @PostMapping("/fulfillments/{fulfillmentId}/picking-confirmations")
    @Operation(operationId = "confirmFulfillmentPicking")
    public ResponseEntity<FulfillmentModels.FulfillmentView> confirmPicking(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody PickingRequest request) {
        FulfillmentLifecycleModels.PickingCommand command = new FulfillmentLifecycleModels.PickingCommand(
                request.pickerIdentityId(), request.startedAt(), request.completedAt(), request.notes(), request.allocationVersion(),
                request.lines().stream().map(line -> new FulfillmentLifecycleModels.PickingLine(
                        line.fulfillmentLineId(), line.skuId(), line.quantity(), line.unit(), line.physicalAllocationLineId(),
                        line.lotId(), line.warehouseId(), Boolean.TRUE.equals(line.fefoOverride()), line.fefoOverrideReason())).toList());
        return fulfillmentMutation(requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().confirmPicking(context, fulfillmentId, version(ifMatch), idempotencyKey, command)));
    }

    @PostMapping("/fulfillments/{fulfillmentId}/shortage-resolutions")
    @Operation(operationId = "resolveFulfillmentShortage")
    public ResponseEntity<FulfillmentModels.FulfillmentView> resolveShortage(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody ShortageResolutionRequest request) {
        FulfillmentLifecycleModels.ShortageResolutionCommand command = new FulfillmentLifecycleModels.ShortageResolutionCommand(
                request.reason(), request.lines().stream().map(line -> new FulfillmentLifecycleModels.ShortageLineCommand(
                        line.fulfillmentLineId(), line.skuId(), line.quantity(), line.unit())).toList());
        return fulfillmentMutation(requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().resolveShortage(context, fulfillmentId, version(ifMatch), idempotencyKey, command)));
    }

    @PostMapping("/fulfillments/{fulfillmentId}/packing")
    @Operation(operationId = "packFulfillment")
    public ResponseEntity<FulfillmentModels.FulfillmentView> pack(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return fulfillmentMutation(requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().pack(context, fulfillmentId, version(ifMatch), idempotencyKey)));
    }

    @PostMapping("/fulfillments/{fulfillmentId}/staging")
    @Operation(operationId = "stageFulfillment")
    public ResponseEntity<FulfillmentModels.FulfillmentView> stage(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return fulfillmentMutation(requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().stage(context, fulfillmentId, version(ifMatch), idempotencyKey)));
    }

    @PostMapping("/fulfillments/{fulfillmentId}/ready-for-dispatch")
    @Operation(operationId = "markFulfillmentReadyForDispatch")
    public ResponseEntity<FulfillmentModels.FulfillmentView> readyForDispatch(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return fulfillmentMutation(requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().readyForDispatch(context, fulfillmentId, version(ifMatch), idempotencyKey)));
    }

    @PostMapping("/fulfillments/{fulfillmentId}/dispatches")
    @Operation(operationId = "dispatchFulfillment")
    public ResponseEntity<FulfillmentModels.FulfillmentView> dispatch(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) FulfillmentModels.DispatchRequest request) {
        return fulfillmentMutation(requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().dispatch(context, fulfillmentId, version(ifMatch), idempotencyKey, request)));
    }

    @GetMapping("/fulfillments/{fulfillmentId}/handoff-evidence/current")
    @Operation(operationId = "getCurrentFulfillmentHandoffEvidence",
            description = "Returns the current handoff record. dispatchActorMembershipId identifies the authenticated actor that performed the handoff command. The legacy warehouseActorMembershipId value is retained unchanged for historical rows and is null for new handoffs unless independent physical-transfer evidence is recorded.")
    public ResponseEntity<FulfillmentModels.HandoffEvidence> currentHandoffEvidence(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId) {
        FulfillmentModels.HandoffEvidence value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().handoffEvidence(context, fulfillmentId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .eTag(etag(value.fulfillmentVersion())).body(value);
    }

    @GetMapping("/deliveries/{deliveryId}")
    @Operation(operationId = "getDelivery")
    public ResponseEntity<FulfillmentModels.DeliveryView> getDelivery(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId) {
        FulfillmentModels.DeliveryView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().getDelivery(context, deliveryId));
        return ResponseEntity.ok().eTag(etag(value.version())).body(value);
    }

    @GetMapping("/fulfillments/{fulfillmentId}/continuation-deliveries")
    @Operation(operationId = "listFulfillmentContinuationDeliveries")
    public ResponseEntity<List<ContinuationDeliveryModels.View>> listContinuations(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.driverAssignments().continuations(context, fulfillmentId)));
    }

    @PostMapping("/fulfillments/{fulfillmentId}/continuation-deliveries/{continuationId}/dispatches")
    @Operation(operationId = "dispatchContinuationDelivery")
    public ResponseEntity<ContinuationDeliveryModels.View> dispatchContinuation(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @PathVariable UUID continuationId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody ContinuationDispatchRequest request) {
        ContinuationDeliveryModels.View value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouseAssignees(),
                composition -> composition.driverAssignments().dispatchContinuation(context, fulfillmentId,
                        continuationId, version(ifMatch), request.responsibleMembershipId(),
                        request.scheduledAt(), idempotencyKey));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag(etag(value.version())).body(value);
    }

    public record ContinuationDispatchRequest(@NotNull UUID responsibleMembershipId, @NotNull Instant scheduledAt) { }

    @GetMapping("/deliveries/{deliveryId}/pod")
    @Operation(operationId = "getCurrentDeliveryProofOfDelivery")
    public ResponseEntity<FulfillmentModels.PodView> currentPod(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId) {
        FulfillmentModels.PodView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().currentPod(context, deliveryId));
        if (value == null) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .eTag(etag(value.deliveryVersion())).body(value);
    }

    @GetMapping("/fulfillments/{fulfillmentId}/outgoing-checks/current")
    @Operation(operationId = "getCurrentOutgoingGoodsCheck")
    public ResponseEntity<OutgoingGoodsCheckModels.Check> currentOutgoingGoodsCheck(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId) {
        OutgoingGoodsCheckModels.Check value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.outgoingGoodsChecks().current(context, fulfillmentId));
        if (value == null) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .eTag(etag(value.fulfillmentVersion())).body(value);
    }

    @GetMapping("/fulfillments/{fulfillmentId}/outgoing-checks/current-summary")
    @Operation(operationId = "getCurrentDispatchOutgoingGoodsCheckSummary")
    public ResponseEntity<OutgoingGoodsCheckModels.DispatchSummary> currentDispatchOutgoingGoodsCheckSummary(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId) {
        OutgoingGoodsCheckModels.DispatchSummary value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.outgoingGoodsChecks().currentDispatchSummary(context, fulfillmentId));
        if (value == null) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .eTag(etag(value.fulfillmentVersion())).body(value);
    }

    @PostMapping("/fulfillments/{fulfillmentId}/outgoing-checks")
    @Operation(operationId = "recordOutgoingGoodsCheck")
    public ResponseEntity<OutgoingGoodsCheckModels.Check> recordOutgoingGoodsCheck(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OutgoingGoodsCheckModels.Request request) {
        OutgoingGoodsCheckModels.Check value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.outgoingGoodsChecks().record(context, fulfillmentId,
                        version(ifMatch), idempotencyKey, request));
        return ResponseEntity.status(value.replayed() ? 200 : 201)
                .cacheControl(CacheControl.noStore()).eTag(etag(value.fulfillmentVersion())).body(value);
    }

    @PostMapping("/fulfillments/{fulfillmentId}/outgoing-discrepancy-resolutions")
    @Operation(operationId = "resolveOutgoingGoodsDiscrepancy")
    public ResponseEntity<OutgoingGoodsCheckModels.DiscrepancyResolution> resolveOutgoingGoodsDiscrepancy(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OutgoingDiscrepancyResolutionRequest request) {
        OutgoingGoodsCheckModels.DiscrepancyResolution value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.outgoingGoodsChecks().resolveDiscrepancy(
                        context, fulfillmentId, version(ifMatch), idempotencyKey,
                        new OutgoingGoodsCheckModels.ResolutionRequest(request.physicalAllocationId(),
                                request.physicalAllocationVersion(), request.discrepancyCheckId(),
                                request.matchingCheckId(), request.reason())));
        return ResponseEntity.status(value.replayed() ? 200 : 201).cacheControl(CacheControl.noStore())
                .eTag(etag(value.fulfillmentVersion())).body(value);
    }

    @PostMapping("/deliveries/{deliveryId}/transit-starts")
    @Operation(operationId = "startDeliveryTransit")
    public ResponseEntity<FulfillmentModels.DeliveryView> startTransit(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return deliveryMutation(requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().startDelivery(context, deliveryId, version(ifMatch), idempotencyKey)));
    }

    @PostMapping("/deliveries/{deliveryId}/attempts")
    @Operation(operationId = "recordDeliveryAttempt")
    public ResponseEntity<FulfillmentModels.DeliveryOutcomeResult> recordAttempt(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody AttemptRequest request) {
        FulfillmentLifecycleModels.AttemptCommand command = new FulfillmentLifecycleModels.AttemptCommand(
                outcome(request.outcome()), request.failureReason(), request.notes(), request.attemptedAt(),
                request.lines() == null ? List.of() : request.lines().stream().map(line ->
                        new FulfillmentLifecycleModels.AttemptLineCommand(line.fulfillmentLineId(), line.skuId(),
                                line.attemptedQuantity(), line.deliveredQuantity(), line.rejectedQuantity(),
                                line.cancelledQuantity(), line.unit())).toList());
        FulfillmentModels.DeliveryOutcomeResult value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().recordAttempt(
                        context, deliveryId, version(ifMatch), idempotencyKey, command));
        return ResponseEntity.ok().eTag(etag(value.delivery().version())).body(value);
    }

    @PostMapping("/deliveries/{deliveryId}/pod")
    @Operation(operationId = "captureDeliveryProofOfDelivery")
    public ResponseEntity<FulfillmentModels.PodView> capturePod(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody PodRequest request) {
        FulfillmentModels.PodView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().capturePod(context, deliveryId, version(ifMatch), idempotencyKey,
                        new FulfillmentLifecycleModels.PodCommand(request.receiverName(), request.capturedAt(), request.notes(),
                                request.photoEvidenceObjectId(), request.signatureEvidenceObjectId())));
        return ResponseEntity.status(201).eTag(etag(value.deliveryVersion())).body(value);
    }

    @PostMapping("/deliveries/{deliveryId}/pod/seals")
    @Operation(operationId = "sealDeliveryProofOfDelivery")
    public ResponseEntity<FulfillmentModels.PodView> sealPod(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) PodSealRequest request) {
        Instant sealedAt = request == null ? null : request.sealedAt();
        FulfillmentModels.PodView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().sealPod(context, deliveryId, version(ifMatch), idempotencyKey, sealedAt));
        return ResponseEntity.ok().eTag(etag(value.deliveryVersion())).body(value);
    }

    @PostMapping("/deliveries/{deliveryId}/temperature-evidence")
    @Operation(operationId = "recordDeliveryTemperatureEvidence")
    public ResponseEntity<FulfillmentModels.TemperatureView> recordTemperature(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody TemperatureRequest request) {
        FulfillmentModels.TemperatureView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().recordTemperature(context, deliveryId, version(ifMatch), idempotencyKey,
                        new FulfillmentLifecycleModels.TemperatureCommand(request.lotId(), request.temperatureCelsius(),
                                request.unit(), request.source(), request.evidenceMetadata(), request.recordedAt())));
        return ResponseEntity.status(201).eTag(etag(value.deliveryVersion())).body(value);
    }

    @PostMapping("/temperature-evidence")
    @Operation(operationId = "recordStockTemperatureEvidence")
    public ResponseEntity<FulfillmentModels.TemperatureEvidenceView> recordStockTemperatureEvidence(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody TemperatureEvidenceRequest request) {
        FulfillmentModels.TemperatureEvidenceView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().recordTemperatureEvidence(context, idempotencyKey,
                        new FulfillmentLifecycleModels.TemperatureEvidenceCommand(request.subjectType(), request.subjectId(),
                                request.value(), request.unit(), request.occurredAt(), request.evidenceObjectId(),
                                request.expectedLotVersion(), request.affectedQuantity(), request.reason(),
                                request.sourceEvidenceId())));
        return ResponseEntity.status(201).body(value);
    }

    @GetMapping("/temperature-evidence/{evidenceId}")
    @Operation(operationId = "getStockTemperatureEvidence")
    public ResponseEntity<FulfillmentModels.TemperatureEvidenceView> getStockTemperatureEvidence(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID evidenceId) {
        return ResponseEntity.ok(requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().temperatureEvidence(context, evidenceId)));
    }

    @GetMapping("/fulfillments/{fulfillmentId}/temperature-evidence/current")
    @Operation(operationId = "getCurrentFulfillmentTemperatureReadiness")
    public ResponseEntity<FulfillmentModels.FulfillmentTemperatureReadiness> currentFulfillmentTemperatureReadiness(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId) {
        FulfillmentModels.FulfillmentTemperatureReadiness value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().fulfillmentTemperatureReadiness(context, fulfillmentId));
        return ResponseEntity.ok().eTag(etag(value.fulfillmentVersion())).body(value);
    }

    @PostMapping("/fulfillments/{fulfillmentId}/temperature-evidence")
    @Operation(operationId = "recordFulfillmentTemperatureEvidence")
    public ResponseEntity<FulfillmentModels.TemperatureEvidenceView> recordFulfillmentTemperatureEvidence(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID fulfillmentId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody FulfillmentTemperatureEvidenceRequest request) {
        FulfillmentModels.TemperatureEvidenceView value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.warehouse(),
                composition -> composition.fulfillment().recordFulfillmentTemperatureEvidence(context,
                        fulfillmentId, version(ifMatch), idempotencyKey,
                        new FulfillmentLifecycleModels.FulfillmentTemperatureEvidenceCommand(
                                request.lotId(), request.value(), request.unit(), request.occurredAt(),
                                request.expectedLotVersion(), request.evidenceObjectId())));
        return ResponseEntity.status(201).eTag(etag(value.fulfillmentVersion())).body(value);
    }

    private static ResponseEntity<FulfillmentModels.FulfillmentView> fulfillmentMutation(FulfillmentModels.FulfillmentView value) {
        return ResponseEntity.ok().eTag(etag(value.version())).body(value);
    }

    private static ResponseEntity<FulfillmentModels.DeliveryView> deliveryMutation(FulfillmentModels.DeliveryView value) {
        return ResponseEntity.ok().eTag(etag(value.version())).body(value);
    }

    private static String etag(long version) { return "\"" + version + "\""; }

    private static long version(String value) {
        if (value == null || value.isBlank()) throw new FulfillmentOperationException("PRECONDITION_REQUIRED", false);
        String candidate = value.trim();
        if (candidate.regionMatches(true, 0, "W/", 0, 2)) candidate = candidate.substring(2).trim();
        candidate = candidate.replace("\"", "");
        try {
            long parsed = Long.parseLong(candidate);
            if (parsed < 0) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException exception) {
            throw new FulfillmentOperationException("PRECONDITION_REQUIRED", false);
        }
    }

    private static DeliveryAttemptOutcome outcome(String value) {
        if (value == null || value.isBlank()) throw new FulfillmentOperationException("DELIVERY_OUTCOME_REQUIRED", false);
        try { return DeliveryAttemptOutcome.valueOf(value.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException exception) {
            throw new FulfillmentOperationException("DELIVERY_OUTCOME_REQUIRED", false);
        }
    }

    public record PickingRequest(UUID pickerIdentityId, Instant startedAt, Instant completedAt,
                                 @PositiveOrZero Long allocationVersion,
                                 @Size(max = 2000) String notes,
                                 @NotNull @Size(min = 1, max = 500) List<@NotNull @Valid PickingLineRequest> lines) { }

    public record PickingLineRequest(@NotNull UUID fulfillmentLineId, @NotNull UUID skuId,
                                     @NotNull @PositiveOrZero BigDecimal quantity,
                                     @NotBlank @Size(max = 32) String unit,
                                     UUID physicalAllocationLineId, UUID lotId, UUID warehouseId,
                                     Boolean fefoOverride, @Size(max = 2000) String fefoOverrideReason) { }

    public record ShortageResolutionRequest(@NotBlank @Size(max = 2000) String reason,
                                            @NotNull @Size(min = 1, max = 500)
                                            List<@NotNull @Valid ShortageResolutionLineRequest> lines) { }

    public record ShortageResolutionLineRequest(@NotNull UUID fulfillmentLineId, @NotNull UUID skuId,
                                                @NotNull @Positive BigDecimal quantity,
                                                @NotBlank @Size(max = 32) String unit) { }

    public record AttemptRequest(@NotBlank @Size(max = 32) String outcome,
                                 @Size(max = 2000) String failureReason,
                                 @Size(max = 2000) String notes, Instant attemptedAt,
                                 @Size(max = 500) List<@NotNull @Valid AttemptLineRequest> lines) { }

    public record AttemptLineRequest(@NotNull UUID fulfillmentLineId, @NotNull UUID skuId,
                                     @NotNull @Positive BigDecimal attemptedQuantity,
                                     @NotNull @PositiveOrZero BigDecimal deliveredQuantity,
                                     @NotNull @PositiveOrZero BigDecimal rejectedQuantity,
                                     @NotNull @PositiveOrZero BigDecimal cancelledQuantity,
                                     @NotBlank @Size(max = 32) String unit) { }

    public record PodRequest(@NotBlank @Size(max = 255) String receiverName,
                             Instant capturedAt, @Size(max = 2000) String notes,
                             UUID photoEvidenceObjectId, UUID signatureEvidenceObjectId) { }

    public record PodSealRequest(Instant sealedAt) { }

    public record TemperatureRequest(UUID lotId, @NotNull BigDecimal temperatureCelsius,
                                     @Size(max = 16) String unit, @Size(max = 64) String source,
                                     @Size(max = 2000) String evidenceMetadata, Instant recordedAt) { }

    public record TemperatureEvidenceRequest(@NotBlank @Size(max = 16) String subjectType,
                                             @NotNull UUID subjectId,
                                             @NotNull BigDecimal value,
                                             @NotBlank @Size(max = 16) String unit,
                                             @NotNull Instant occurredAt,
                                             UUID evidenceObjectId,
                                             @PositiveOrZero Long expectedLotVersion,
                                             @Positive BigDecimal affectedQuantity,
                                             @Size(max = 2000) String reason,
                                             UUID sourceEvidenceId) { }

    public record FulfillmentTemperatureEvidenceRequest(@NotNull UUID lotId,
                                                        @NotNull BigDecimal value,
                                                        @NotBlank @Size(max = 16) String unit,
                                                        @NotNull Instant occurredAt,
                                                        @jakarta.validation.constraints.PositiveOrZero Long expectedLotVersion,
                                                        UUID evidenceObjectId) {
        public FulfillmentTemperatureEvidenceRequest(UUID lotId, BigDecimal value, String unit, Instant occurredAt) {
            this(lotId, value, unit, occurredAt, null, null);
        }
    }

    public record OutgoingDiscrepancyResolutionRequest(@NotNull UUID physicalAllocationId,
                                                         @PositiveOrZero long physicalAllocationVersion,
                                                         @NotNull UUID discrepancyCheckId,
                                                         @NotNull UUID matchingCheckId,
                                                         @NotBlank @Size(max = 1000) String reason) { }
}
