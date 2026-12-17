package com.nexa.api.fulfillmentdelivery.presentation;

import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryModels.AttemptStartResult;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryModels.ArrivalView;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryModels.ProofEvidenceKind;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryModels.ProofOfDeliveryView;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryModels.DeliveryView;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentLifecycleModels;
import com.nexa.api.fulfillmentdelivery.application.port.FulfillmentDeliveryRequestRunner;
import com.nexa.api.fulfillmentdelivery.domain.model.delivery.DeliveryAttemptOutcome;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Protected BC-06 driver routes; every read is scoped to the current assignment. */
@RestController
@Profile("!test")
@RequestMapping("/api/v1/driver/deliveries")
@Tag(name = "Fulfillment & Delivery")
@SecurityRequirement(name = "bearerAuth")
public final class DriverDeliveryController {
    private static final String ACCESS = "com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext";
    private final FulfillmentDeliveryRequestRunner requests;

    public DriverDeliveryController(FulfillmentDeliveryRequestRunner requests) {
        this.requests = requests;
    }

    @GetMapping
    @Operation(operationId = "listCurrentDriverDeliveries")
    public List<DeliveryView> list(@RequestAttribute(ACCESS) CurrentAccessContext context) {
        return requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.driver(),
                composition -> composition.driverDeliveries().listAssigned(context));
    }

    @GetMapping("/{deliveryId}")
    @Operation(operationId = "getCurrentDriverDelivery")
    public ResponseEntity<DeliveryView> get(@RequestAttribute(ACCESS) CurrentAccessContext context,
                                            @PathVariable UUID deliveryId) {
        DeliveryView value = requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.driver(),
                composition -> composition.driverDeliveries().getAssigned(context, deliveryId));
        return ResponseEntity.ok().eTag(etag(value.version())).body(value);
    }

    @PostMapping("/{deliveryId}/attempts")
    @Operation(operationId = "startCurrentDriverDeliveryAttempt")
    public ResponseEntity<AttemptStartResult> start(@RequestAttribute(ACCESS) CurrentAccessContext context,
                                                     @PathVariable UUID deliveryId,
                                                     @RequestHeader(name = "If-Match", required = false) String ifMatch,
                                                     @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        AttemptStartResult value = requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.driver(),
                composition -> composition.driverDeliveries().startAttempt(context, deliveryId, version(ifMatch), key));
        return ResponseEntity.status(value.replayed() ? 200 : 201)
                .eTag(etag(value.delivery().version())).body(value);
    }

    @PostMapping("/{deliveryId}/attempts/{attemptId}/outcomes")
    @Operation(operationId = "recordCurrentDriverAttemptOutcome")
    public ResponseEntity<FulfillmentModels.DeliveryOutcomeResult> recordOutcome(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId,
            @PathVariable UUID attemptId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody AttemptOutcomeRequest request) {
        FulfillmentLifecycleModels.AttemptCommand command = new FulfillmentLifecycleModels.AttemptCommand(
                outcome(request.outcome()), request.failureReason(), request.notes(), request.attemptedAt(),
                request.lines() == null ? List.of() : request.lines().stream().map(line ->
                        new FulfillmentLifecycleModels.AttemptLineCommand(line.fulfillmentLineId(), line.skuId(),
                                line.attemptedQuantity(), line.deliveredQuantity(), line.rejectedQuantity(),
                                line.cancelledQuantity(), line.unit())).toList());
        FulfillmentModels.DeliveryOutcomeResult value = requests.execute(context,
                FulfillmentDeliveryRequestRunner.Requirements.driver(),
                composition -> composition.driverDeliveries().recordOutcome(
                        context, deliveryId, attemptId, version(ifMatch), key, command));
        return ResponseEntity.ok().eTag(etag(value.delivery().version())).body(value);
    }

    @PostMapping("/{deliveryId}/attempts/{attemptId}/arrivals")
    @Operation(operationId = "signalCurrentDriverArrival")
    public ResponseEntity<ArrivalView> signalArrival(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId,
            @PathVariable UUID attemptId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        ArrivalView value = requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.driver(),
                composition -> composition.driverDeliveries().signalArrival(
                        context, deliveryId, attemptId, version(ifMatch), key));
        return ResponseEntity.status(value.replayed() ? 200 : 201)
                .eTag(etag(value.deliveryVersion())).body(value);
    }

    @PostMapping("/{deliveryId}/attempts/{attemptId}/proof-of-delivery")
    @Operation(operationId = "createCurrentDriverProofOfDelivery")
    public ResponseEntity<ProofOfDeliveryView> createProofOfDelivery(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId,
            @PathVariable UUID attemptId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody ProofOfDeliveryCreateRequest request) {
        ProofOfDeliveryView value = requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.driver(),
                composition -> composition.driverDeliveries().createProofOfDelivery(context, deliveryId, attemptId,
                        version(ifMatch), key, new FulfillmentLifecycleModels.DriverProofCommand(
                                request.receiverName(), request.capturedAt(), request.notes())));
        return ResponseEntity.status(value.replayed() ? 200 : 201)
                .eTag(etag(value.deliveryVersion())).body(value);
    }

    @PostMapping("/{deliveryId}/attempts/{attemptId}/proof-of-delivery/{podId}/evidence")
    @Operation(operationId = "attachCurrentDriverProofEvidence")
    public ResponseEntity<ProofOfDeliveryView> attachProofEvidence(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID deliveryId,
            @PathVariable UUID attemptId,
            @PathVariable UUID podId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody ProofEvidenceAttachmentRequest request) {
        ProofOfDeliveryView value = requests.execute(context, FulfillmentDeliveryRequestRunner.Requirements.driver(),
                composition -> composition.driverDeliveries().attachProofEvidence(context, deliveryId, attemptId, podId,
                        version(ifMatch), key, request.kind(), request.evidenceObjectId()));
        return ResponseEntity.status(value.replayed() ? 200 : 201)
                .eTag(etag(value.deliveryVersion())).body(value);
    }

    private static DeliveryAttemptOutcome outcome(String value) {
        try {
            return DeliveryAttemptOutcome.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException exception) {
            throw new com.nexa.api.fulfillmentdelivery.application.exception.FulfillmentOperationException(
                    "DELIVERY_OUTCOME_INVALID", false);
        }
    }

    public record AttemptOutcomeRequest(@NotBlank @Size(max = 32) String outcome,
                                        @Size(max = 2000) String failureReason,
                                        @Size(max = 2000) String notes, Instant attemptedAt,
                                        @Size(max = 500) List<@NotNull @Valid AttemptLineRequest> lines) { }

    public record AttemptLineRequest(@NotNull UUID fulfillmentLineId, @NotNull UUID skuId,
                                     @NotNull @Positive BigDecimal attemptedQuantity,
                                     @NotNull @PositiveOrZero BigDecimal deliveredQuantity,
                                     @NotNull @PositiveOrZero BigDecimal rejectedQuantity,
                                     @NotNull @PositiveOrZero BigDecimal cancelledQuantity,
                                     @NotBlank @Size(max = 32) String unit) { }

    public record ProofOfDeliveryCreateRequest(@NotBlank @Size(max = 160) String receiverName,
                                               Instant capturedAt, @Size(max = 2000) String notes) { }

    public record ProofEvidenceAttachmentRequest(@NotNull ProofEvidenceKind kind,
                                                  @NotNull UUID evidenceObjectId) { }

    private static String etag(long version) { return "\"" + version + "\""; }

    private static long version(String value) {
        if (value == null || value.isBlank()) throw new com.nexa.api.fulfillmentdelivery.application.exception.FulfillmentOperationException("PRECONDITION_REQUIRED", false);
        String candidate = value.trim();
        if (candidate.regionMatches(true, 0, "W/", 0, 2)) candidate = candidate.substring(2).trim();
        try {
            long parsed = Long.parseLong(candidate.replace("\"", ""));
            if (parsed < 0) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException exception) {
            throw new com.nexa.api.fulfillmentdelivery.application.exception.FulfillmentOperationException("PRECONDITION_INVALID", false);
        }
    }
}
