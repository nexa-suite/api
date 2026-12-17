package com.nexa.api.fulfillmentdelivery.application.port;

import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels.DeliveryOutcomeResult;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels.DeliveryView;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels.PodView;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels.TemperatureView;
import com.nexa.api.fulfillmentdelivery.application.model.FulfillmentModels.TemperatureEvidenceView;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryModels.ProofOfDeliveryView;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryModels.ProofOfDeliveryCreateRequest;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryModels.ProofEvidenceRequest;
import com.nexa.api.fulfillmentdelivery.domain.model.delivery.DeliveryAttemptOutcome;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** BC-06 delivery outcome port. */
public interface DeliveryPersistencePort {
    DeliveryView find(UUID tenantId, UUID workspaceId, UUID deliveryId);

    Optional<PodView> findPodByDelivery(UUID tenantId, UUID workspaceId, UUID deliveryId);

    DeliveryView transition(TransitionRequest request);

    record RecordedAttempt(DeliveryOutcomeResult result, boolean replayed) { }

    RecordedAttempt recordAttempt(AttemptRequest request);

    PodView capturePod(PodRequest request);

    ProofOfDeliveryView createDriverPod(ProofOfDeliveryCreateRequest request);

    ProofOfDeliveryView findDriverPodEvidenceReplay(UUID tenantId, UUID workspaceId,
                                                     UUID actorMembershipId, String idempotencyKey,
                                                     String requestHash);

    ProofOfDeliveryView attachDriverPodEvidence(ProofEvidenceRequest request);

    PodView sealPod(PodSealRequest request);

    TemperatureView recordTemperature(TemperatureRequest request);

    TemperatureEvidenceView recordTemperatureEvidence(TemperatureEvidenceRequest request);

    default Optional<TemperatureEvidenceView> findTemperatureEvidence(UUID tenantId, UUID workspaceId, UUID evidenceId) {
        return Optional.empty();
    }

    default Optional<TemperatureEvidenceView> findWarehouseTemperatureSource(UUID tenantId, UUID workspaceId,
                                                                              UUID evidenceId, UUID warehouseId) {
        return Optional.empty();
    }

    default Optional<TemperatureEvidenceView> findStockTemperatureEvidenceReplay(UUID tenantId, UUID workspaceId,
                                                                                  UUID actorMembershipId,
                                                                                  String idempotencyKey,
                                                                                  String requestHash) {
        return Optional.empty();
    }

    default Optional<TemperatureEvidenceView> findFulfillmentTemperatureEvidenceReplay(UUID tenantId,
                                                                                         UUID workspaceId,
                                                                                         UUID actorMembershipId,
                                                                                         String idempotencyKey) {
        return Optional.empty();
    }

    default Optional<TemperatureEvidenceView> latestFulfillmentTemperatureEvidence(UUID tenantId, UUID workspaceId,
                                                                                     UUID fulfillmentId, UUID lotId,
                                                                                     long fulfillmentVersion) {
        return Optional.empty();
    }

    record TransitionRequest(UUID tenantId, UUID workspaceId, UUID deliveryId,
                             long expectedVersion, UUID actorMembershipId, String operation,
                             String targetStatus, String idempotencyKey, String requestHash,
                             String reason, Instant now) { }

    record AttemptRequest(UUID tenantId, UUID workspaceId, UUID deliveryId, UUID clientAccountId,
                          long expectedVersion, UUID actorMembershipId, String idempotencyKey,
                          String requestHash, DeliveryAttemptOutcome outcome, String failureReason,
                          String notes, Instant attemptedAt, List<AttemptLine> lines) {
        public AttemptRequest {
            if (tenantId == null || workspaceId == null || deliveryId == null || clientAccountId == null
                    || actorMembershipId == null || idempotencyKey == null || idempotencyKey.isBlank()
                    || requestHash == null || !requestHash.matches("[0-9a-f]{64}") || outcome == null) {
                throw new IllegalArgumentException("Delivery attempt request is incomplete");
            }
            lines = List.copyOf(lines == null ? List.of() : lines);
        }
    }

    record AttemptLine(UUID fulfillmentLineId, UUID skuId, BigDecimal attemptedQuantity,
                       BigDecimal deliveredQuantity, BigDecimal rejectedQuantity,
                       BigDecimal cancelledQuantity, BigDecimal unitPriceAmount,
                       String currency, String unit) { }

    record PodRequest(UUID tenantId, UUID workspaceId, UUID deliveryId, long expectedVersion,
                      UUID actorMembershipId, String idempotencyKey, String requestHash,
                      String receiverName, Instant capturedAt, String notes,
                      UUID photoEvidenceObjectId, UUID signatureEvidenceObjectId) { }

    record PodSealRequest(UUID tenantId, UUID workspaceId, UUID deliveryId, long expectedVersion,
                          UUID actorMembershipId, String idempotencyKey, String requestHash, Instant sealedAt) { }

    record TemperatureRequest(UUID tenantId, UUID workspaceId, UUID deliveryId, UUID lotId,
                              UUID actorMembershipId, String idempotencyKey, String requestHash,
                              BigDecimal temperatureCelsius, String unit, String source,
                              String evidenceMetadata, Instant recordedAt, long expectedVersion) { }

    record TemperatureEvidenceRequest(UUID tenantId, UUID workspaceId, String subjectType, UUID subjectId,
                                      UUID lotId, UUID warehouseId, UUID zoneId, UUID actorMembershipId,
                                      String idempotencyKey, String requestHash, BigDecimal value,
                                      BigDecimal temperatureCelsius, String unit, String status,
                                      Instant occurredAt, Long fulfillmentVersion, UUID evidenceId,
                                      UUID evidenceObjectId, Long expectedLotVersion, Long resultingLotVersion,
                                      UUID inventoryTemperatureEvaluationId, String inventoryLotStatus,
                                      BigDecimal affectedQuantity, String reason,
                                      UUID sourceEvidenceId) {
        public TemperatureEvidenceRequest(UUID tenantId, UUID workspaceId, String subjectType, UUID subjectId,
                                          UUID lotId, UUID warehouseId, UUID zoneId, UUID actorMembershipId,
                                          String idempotencyKey, String requestHash, BigDecimal value,
                                          BigDecimal temperatureCelsius, String unit, String status,
                                          Instant occurredAt, Long fulfillmentVersion, UUID evidenceId,
                                          UUID evidenceObjectId, Long expectedLotVersion, Long resultingLotVersion,
                                          UUID inventoryTemperatureEvaluationId, String inventoryLotStatus,
                                          BigDecimal affectedQuantity) {
            this(tenantId, workspaceId, subjectType, subjectId, lotId, warehouseId, zoneId, actorMembershipId,
                    idempotencyKey, requestHash, value, temperatureCelsius, unit, status, occurredAt,
                    fulfillmentVersion, evidenceId, evidenceObjectId, expectedLotVersion, resultingLotVersion,
                    inventoryTemperatureEvaluationId, inventoryLotStatus, affectedQuantity, null, null);
        }

        public TemperatureEvidenceRequest(UUID tenantId, UUID workspaceId, String subjectType, UUID subjectId,
                                          UUID lotId, UUID warehouseId, UUID zoneId, UUID actorMembershipId,
                                          String idempotencyKey, String requestHash, BigDecimal value,
                                          BigDecimal temperatureCelsius, String unit, String status,
                                          Instant occurredAt, Long fulfillmentVersion) {
            this(tenantId, workspaceId, subjectType, subjectId, lotId, warehouseId, zoneId, actorMembershipId,
                    idempotencyKey, requestHash, value, temperatureCelsius, unit, status, occurredAt,
                    fulfillmentVersion, null, null, null, null, null, null, null, null, null);
        }

        public TemperatureEvidenceRequest(UUID tenantId, UUID workspaceId, String subjectType, UUID subjectId,
                                          UUID lotId, UUID warehouseId, UUID zoneId, UUID actorMembershipId,
                                          String idempotencyKey, String requestHash, BigDecimal value,
                                          BigDecimal temperatureCelsius, String unit, String status,
                                          Instant occurredAt) {
            this(tenantId, workspaceId, subjectType, subjectId, lotId, warehouseId, zoneId, actorMembershipId,
                    idempotencyKey, requestHash, value, temperatureCelsius, unit, status, occurredAt,
                    null, null, null, null, null, null, null, null, null, null);
        }
    }
}
