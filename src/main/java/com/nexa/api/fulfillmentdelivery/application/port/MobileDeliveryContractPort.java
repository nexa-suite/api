package com.nexa.api.fulfillmentdelivery.application.port;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** BC-06 persistence boundary for the ephemeral buyer handoff and receipt fact. */
public interface MobileDeliveryContractPort {
    HandoffIssue issue(IssueRequest request);

    HandoffValidation validate(ValidationRequest request);

    DispatchHandoffIssue issueDispatchHandoff(DispatchHandoffIssueRequest request);

    DispatchHandoffValidation validateDispatchHandoff(DispatchHandoffValidationRequest request);

    BuyerReceipt recordReceipt(ReceiptRequest request);

    BuyerReceiptAcceptance recordAcceptance(AcceptanceRequest request);

    record IssueRequest(UUID tenantId, UUID workspaceId, UUID deliveryId, UUID attemptId,
                        UUID actorMembershipId, UUID actorUserId, String idempotencyKey,
                        String requestHash, String tokenHash, Instant issuedAt, Instant expiresAt) { }

    record HandoffIssue(UUID handoffId, UUID deliveryId, UUID attemptId, Instant expiresAt,
                        String status, boolean replayed) { }

    record ValidationRequest(UUID tenantId, UUID workspaceId, UUID buyerMembershipId,
                             UUID customerAccountId, String tokenHash, Instant now) { }

    record HandoffValidation(UUID handoffId, UUID deliveryId, UUID attemptId,
                             Instant expiresAt, String deliveryStatus, BigDecimal deliveredQuantity) { }

    record DispatchHandoffIssueRequest(UUID tenantId, UUID workspaceId, UUID deliveryId, UUID assignmentId,
                                       UUID actorMembershipId, String idempotencyKey, String requestHash,
                                       String tokenHash, Instant issuedAt, Instant expiresAt) { }

    record DispatchHandoffIssue(UUID handoffId, UUID deliveryId, UUID assignmentId, long deliveryVersion,
                                Instant expiresAt, String status, boolean replayed) { }

    record DispatchHandoffValidationRequest(UUID tenantId, UUID workspaceId, UUID deliveryId, UUID assignmentId,
                                            UUID driverMembershipId, UUID driverUserId, String tokenHash, Instant now) { }

    record DispatchHandoffValidation(UUID handoffId, UUID deliveryId, UUID assignmentId, long deliveryVersion,
                                     Instant expiresAt, String status) { }

    record ReceiptRequest(UUID tenantId, UUID workspaceId, UUID deliveryId,
                          UUID buyerMembershipId, UUID customerAccountId, String tokenHash,
                          String decision, BigDecimal acceptedQuantity, String reason,
                          String idempotencyKey, String requestHash, Instant now) { }

    record AcceptanceRequest(UUID tenantId, UUID workspaceId, UUID buyerMembershipId,
                             UUID customerAccountId, String tokenHash, UUID expectedDeliveryId,
                             BigDecimal expectedAcceptedQuantity, boolean allowPartial, String idempotencyKey,
                             String requestHash, Instant now) { }

    record BuyerReceipt(UUID id, UUID deliveryId, UUID attemptId, String decision,
                        BigDecimal driverDeliveredQuantity, BigDecimal acceptedQuantity,
                        String reason, Instant occurredAt, boolean replayed) { }

    record BuyerReceiptAcceptance(UUID receiptId, UUID deliveryId, UUID attemptId, UUID podId,
                                  UUID salesOrderId, BigDecimal acceptedQuantity, Instant occurredAt,
                                  String deliveryStatus, String podStatus, long deliveryVersion,
                                  boolean podSealedNow, boolean allOrderQuantityReceived, boolean replayed) {
        public BuyerReceiptAcceptance(UUID receiptId, UUID deliveryId, UUID attemptId, UUID podId,
                                      BigDecimal acceptedQuantity, Instant occurredAt,
                                      String deliveryStatus, String podStatus, boolean replayed) {
            this(receiptId, deliveryId, attemptId, podId, null, acceptedQuantity, occurredAt,
                    deliveryStatus, podStatus, 0L, false, false, replayed);
        }
    }
}
