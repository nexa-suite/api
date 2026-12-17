package com.nexa.api.customerbuyerrelationships.application.publicapi;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Routing references for an immutable message, kept separate from its private contents. */
public record BuyerSalesMessageSent(UUID clientAccountId, UUID recipientMembershipId,
                                    BuyerSalesMessage.SenderKind senderKind) {
    public static final String EVENT_TYPE = "BuyerSalesMessageSent.v1";
    public static final String AGGREGATE_TYPE = "BuyerSalesMessage";

    public BuyerSalesMessageSent {
        Objects.requireNonNull(clientAccountId, "Client account is required");
        Objects.requireNonNull(recipientMembershipId, "Recipient membership is required");
        Objects.requireNonNull(senderKind, "Sender kind is required");
    }

    public Map<String, Object> payload() {
        return Map.of("clientAccountId", clientAccountId, "recipientMembershipId", recipientMembershipId,
                "senderKind", senderKind.name());
    }
}
