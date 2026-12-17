package com.nexa.api.inventoryavailability.application.port;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.inventoryavailability.application.WarehouseOperationsService;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public interface WarehouseInventoryPersistencePort {
    com.nexa.api.inventoryavailability.application.WarehouseDeliveryReturns deliveryReturns();
    WarehouseOperationsService.Page<WarehouseOperationsService.LotSummary> lots(CurrentAccessContext context, String catalogItemId, String warehouseId, String zoneId, String status, int page, int size, String sort);
    WarehouseOperationsService.Page<WarehouseOperationsService.MovementSummary> movements(CurrentAccessContext context, String lotId, int page, int size, String sort);
    WarehouseOperationsService.LotSummary lot(CurrentAccessContext context, String id);
    WarehouseOperationsService.TemperatureReadingsSummary temperatureReadings(CurrentAccessContext context,
            String lotId, int page, int size);
    WarehouseOperationsService.LotSummary receive(CurrentAccessContext context, WarehouseOperationsService.Receipt receipt, String key, String correlation);
    WarehouseOperationsService.LotSummary adjust(CurrentAccessContext context, String lotId, BigDecimal quantity, boolean inbound, String reason, long expected, String key, String correlation);
    WarehouseOperationsService.LotSummary waste(CurrentAccessContext context, String lotId, BigDecimal quantity, String reason, long expected, String key, String correlation);
    WarehouseOperationsService.LotSummary blockLot(CurrentAccessContext context, String lotId, long expected, String reason, String key, String correlation);
    WarehouseOperationsService.LotSummary quarantineLot(CurrentAccessContext context, String lotId, long expected, String reason, String key, String correlation);
    WarehouseOperationsService.LotSummary restoreLot(CurrentAccessContext context, String lotId, long expected, String reason, String key, String correlation);
    WarehouseOperationsService.LotSummary disposeLot(CurrentAccessContext context, String lotId, String disposition, long expected, String reason, String key, String correlation);
    WarehouseOperationsService.LotSummary disposeTemperatureQuantity(CurrentAccessContext context, String lotId,
            String disposition, BigDecimal affectedQuantity, UUID temperatureEvaluationId, long expected,
            String reason, String key, String correlation);
    WarehouseOperationsService.CycleCountRecord recordCycleCount(CurrentAccessContext context, String lotId,
            WarehouseOperationsService.CycleCountCommand command, long expectedLotVersion, String key, String correlation);
    WarehouseOperationsService.CycleCountCorrection applyCycleCountCorrection(CurrentAccessContext context,
            String countId, long expectedLotVersion, String key, String correlation);
    List<WarehouseOperationsService.Availability> availability(CurrentAccessContext context, List<String> ids);
    List<WarehouseOperationsService.Availability> warehouseAvailability(CurrentAccessContext context, String warehouseId, List<String> ids);
}
