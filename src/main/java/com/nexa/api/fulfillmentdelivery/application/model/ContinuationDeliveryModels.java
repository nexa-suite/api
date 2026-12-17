package com.nexa.api.fulfillmentdelivery.application.model;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class ContinuationDeliveryModels {
    private ContinuationDeliveryModels() { }

    @Schema(name = "ContinuationDeliveryView")
    public record View(UUID id, UUID parentDeliveryId, UUID deliveryId, String status,
                       String deliveryStatus, long version, Instant scheduledAt, List<Line> lines) { }

    @Schema(name = "ContinuationDeliveryLine")
    public record Line(UUID fulfillmentLineId, UUID skuId, BigDecimal quantity, String unit) { }
}
