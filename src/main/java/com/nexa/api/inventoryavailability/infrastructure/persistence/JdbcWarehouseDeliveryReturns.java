package com.nexa.api.inventoryavailability.infrastructure.persistence;

import com.nexa.api.inventoryavailability.application.WarehouseDeliveryReturns;
import com.nexa.api.inventoryavailability.application.WarehouseOperationsService.LotSummary;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.PermissionKey;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.ResultSetExtractor;

import static com.nexa.api.inventoryavailability.infrastructure.persistence.WarehousePersistenceSupport.*;

final class JdbcWarehouseDeliveryReturns implements WarehouseDeliveryReturns {
    private static final String RECEIVE = "delivery-return-receipt";
    private static final String DISPOSE = "delivery-return-disposition";
    private static final String LOT_COLUMNS = """
        h.attempt_id, a.id allocation_line_id, h.order_number, a.unit, lot.batch_number,
        a.catalog_item_id sku_code, w.name warehouse_name, a.lot_id, a.warehouse_id, h.allocation_id
        """;
    private static final String JOINS = """
        join warehouse.inventory_lot lot on (lot.tenant_id, lot.workspace_id, lot.id) = (a.tenant_id,a.workspace_id,a.lot_id)
        join warehouse.warehouse w on (w.tenant_id,w.workspace_id,w.id) = (a.tenant_id,a.workspace_id,a.warehouse_id)
        """;
    private static final String EXPECTATIONS = """
        from warehouse.delivery_return_attempt h
        join warehouse.delivery_return_expectation e on e.attempt_id = h.attempt_id
        join warehouse.physical_allocation_line a
          on (h.tenant_id,h.workspace_id,h.allocation_id,e.sku_id) = (a.tenant_id,a.workspace_id,a.physical_allocation_id,a.sku_id)
        """ + JOINS;
    private static final String SCOPED = " where h.tenant_id=? and h.workspace_id=?";
    private static final String CANDIDATES = "select " + LOT_COLUMNS + """
        , least(e.quantity-coalesce(attempt_receipts.quantity,0),
                a.consumed_quantity-coalesce(line_receipts.quantity,0)) maximum_quantity
        """ + EXPECTATIONS + """
        left join lateral (
            select sum(r.quantity) quantity from warehouse.delivery_return_receipt r
            where (r.tenant_id,r.workspace_id,r.attempt_id,r.sku_id) = (h.tenant_id,h.workspace_id,h.attempt_id,e.sku_id)
        ) attempt_receipts on true
        left join lateral (
            select sum(r.quantity) quantity from warehouse.delivery_return_receipt r
            where (r.tenant_id,r.workspace_id,r.allocation_line_id) = (a.tenant_id,a.workspace_id,a.id)
        ) line_receipts on true
        """ + SCOPED;
    private static final String RECEIPTS = "select " + LOT_COLUMNS + """
        , r.id, r.quantity, r.status, r.version, r.receive_reason, r.received_at, r.disposition_reason
        from warehouse.delivery_return_receipt r
        join warehouse.delivery_return_attempt h
          on (h.tenant_id,h.workspace_id,h.attempt_id) = (r.tenant_id,r.workspace_id,r.attempt_id)
        join warehouse.physical_allocation_line a
          on (r.tenant_id,r.workspace_id,r.allocation_line_id) = (a.tenant_id,a.workspace_id,a.id)
        """ + JOINS + SCOPED;

    private final WarehouseJdbcSupport db;

    JdbcWarehouseDeliveryReturns(WarehouseJdbcSupport db) {
        this.db = db;
    }

    @Override
    public Queue list(CurrentAccessContext context, int page, int size) {
        context.requirePermission(PermissionKey.INVENTORY_READ);
        if (page < 0 || size < 1 || size > 100) throw error("INVALID_REQUEST", false);
        List<Object> args = new ArrayList<>(List.of(tenant(context), workspace(context)));
        String grant = db.warehouseIdPredicate(context, "a.warehouse_id", args);
        args.add(size + 1);
        args.add((long) page * size);
        var candidates = db.jdbc.query(CANDIDATES + grant + """
             and w.status='ACTIVE'
             and e.quantity > coalesce(attempt_receipts.quantity,0)
             and a.consumed_quantity > coalesce(line_receipts.quantity,0)
             order by h.order_number desc, h.attempt_id, a.id limit ? offset ?
            """, (rs, row) -> candidate(rs), args.toArray());
        var receipts = db.jdbc.query(RECEIPTS + grant + """
             order by (r.status='HOLD') desc, r.received_at desc, r.id limit ? offset ?
            """, receiptMapper(context), args.toArray());
        return new Queue(candidates.stream().limit(size).toList(), receipts.stream().limit(size).toList(),
                candidates.size() > size || receipts.size() > size);
    }

    @Override
    public Receipt receive(CurrentAccessContext context, UUID attemptId, UUID allocationLineId, BigDecimal quantity,
                           String reason, String key) {
        context.requirePermission(PermissionKey.INVENTORY_RECEIVE);
        requireIdempotency(key);
        String notes = bounded(reason, "reason", 500);
        if (quantity == null || quantity.signum() <= 0 || quantity.stripTrailingZeros().scale() > 4) {
            throw error("INVALID_REQUEST", false);
        }
        String operation = RECEIVE + ":" + context.membershipId().value();
        String hash = WarehouseJdbcSupport.requestHash(operation, attemptId, allocationLineId,
                quantity.stripTrailingZeros().toPlainString(), notes);
        db.lockIdempotency(context, operation, key);
        var prior = db.idempotent(context, operation, key);
        if (prior != null) {
            db.requireSamePayload(prior, hash);
            return receipt(context, uuid(prior.resourceId()), false);
        }

        UUID allocationId = db.jdbc.query("select h.allocation_id, a.warehouse_id " + EXPECTATIONS + SCOPED
                        + " and h.attempt_id=? and a.id=? and a.consumed_quantity>0",
                (rs, row) -> {
                    db.requireActiveWarehouse(context, rs.getObject("warehouse_id", UUID.class));
                    return rs.getObject("allocation_id", UUID.class);
                }, tenant(context), workspace(context), attemptId, allocationLineId).stream().findFirst()
                .orElseThrow(() -> error("DELIVERY_RETURN_NOT_FOUND", true));

        // Serialize both budgets: the rejected amount per attempt/SKU and the shipped amount per lot.
        db.jdbc.query("select pg_advisory_xact_lock(hashtextextended(?,0))", (ResultSetExtractor<Void>) rs -> null,
                "warehouse-delivery-return|" + tenant(context) + "|" + workspace(context) + "|" + allocationId);
        var current = db.jdbc.query(CANDIDATES + " and h.attempt_id=? and a.id=?",
                (rs, row) -> new ReturnBudget(candidate(rs), rs.getObject("warehouse_id", UUID.class)),
                tenant(context), workspace(context), attemptId, allocationLineId).getFirst();
        db.requireActiveWarehouse(context, current.warehouseId());
        if (quantity.compareTo(current.candidate().maximumQuantity()) > 0) {
            throw error("DELIVERY_RETURN_QUANTITY_EXCEEDED", false);
        }
        UUID id = UUID.randomUUID();
        db.jdbc.update("""
            insert into warehouse.delivery_return_receipt
                (id,tenant_id,workspace_id,attempt_id,sku_id,allocation_line_id,quantity,receive_reason,received_by)
            select ?,tenant_id,workspace_id,?,sku_id,id,?,?,?
            from warehouse.physical_allocation_line where tenant_id=? and workspace_id=? and id=?
            """, id, attemptId, quantity, notes, context.membershipId().value(),
                tenant(context), workspace(context), allocationLineId);
        db.saveIdempotency(context, operation, key, hash, id.toString());
        return receipt(context, id, false);
    }

    @Override
    public Receipt dispose(CurrentAccessContext context, UUID id, long version, String decision, String reason,
                           String key, String correlation) {
        String normalized = enumValue(decision, "decision", "RELEASE", "WASTE", "RETURN_TO_SUPPLIER");
        context.requirePermission("RELEASE".equals(normalized) ? PermissionKey.INVENTORY_RELEASE : PermissionKey.INVENTORY_WASTE);
        requireIdempotency(key);
        String notes = bounded(reason, "reason", 500);
        String operation = DISPOSE + ":" + context.membershipId().value();
        String hash = WarehouseJdbcSupport.requestHash(operation, id, version, normalized, notes);
        db.lockIdempotency(context, operation, key);
        var prior = db.idempotent(context, operation, key);
        if (prior != null) {
            db.requireSamePayload(prior, hash);
            return receipt(context, id, false);
        }
        Receipt current = receipt(context, id, true);
        if (current.version() != version || !"HOLD".equals(current.status())) throw error("CONCURRENCY_CONFLICT", false);
        UUID lotId = db.jdbc.queryForObject("""
            select lot_id from warehouse.physical_allocation_line where tenant_id=? and workspace_id=? and id=?
            """, UUID.class, tenant(context), workspace(context), current.allocationLineId());
        LotSummary source = db.loadLot(context, lotId, "RELEASE".equals(normalized));
        db.requireActiveWarehouse(context, uuid(source.warehouseId()));
        String status = switch (normalized) {
            case "RELEASE" -> "RELEASED";
            case "WASTE" -> "WASTED";
            case "RETURN_TO_SUPPLIER" -> "RETURNED_TO_SUPPLIER";
            default -> throw error("INVALID_REQUEST", false);
        };
        if ("RELEASE".equals(normalized)) {
            if (!releaseAllowed(context, source)) throw error("DELIVERY_RETURN_RELEASE_BLOCKED", false);
            BigDecimal stockAfter = source.onHand().add(current.quantity());
            db.jdbc.update("""
                update warehouse.inventory_lot set stock_quantity=?,status='AVAILABLE',version=version+1
                where tenant_id=? and workspace_id=? and id=?
                """, stockAfter, tenant(context), workspace(context), lotId);
            db.insertMovement(context, uuid(source.warehouseId()), uuid(source.zoneId()), lotId,
                    source.catalogItemId(), uuid(source.skuId()), "ADJUSTMENT_IN", current.quantity(), source.unit(),
                    source.onHand(), stockAfter, source.reserved(), source.reserved(),
                    "Delivery return released (" + id + "): " + notes, correlation, now());
            db.appendEvent(context, lotId, "warehouse.lot.adjusted", "lot", "AVAILABLE", now());
        }
        db.jdbc.update("""
            update warehouse.delivery_return_receipt
            set status=?,version=version+1,disposition_reason=?,disposed_by=?,disposed_at=current_timestamp
            where tenant_id=? and workspace_id=? and id=? and version=?
            """, status, notes, context.membershipId().value(), tenant(context), workspace(context), id, version);
        db.saveIdempotency(context, operation, key, hash, id.toString());
        return receipt(context, id, false);
    }

    private Receipt receipt(CurrentAccessContext context, UUID id, boolean lock) {
        List<Object> args = new ArrayList<>(List.of(tenant(context), workspace(context), id));
        String scope = db.warehouseIdPredicate(context, "a.warehouse_id", args);
        return db.jdbc.query(RECEIPTS + " and r.id=?" + scope + (lock ? " for update of r" : ""),
                        receiptMapper(context), args.toArray()).stream().findFirst()
                .orElseThrow(() -> error("DELIVERY_RETURN_NOT_FOUND", true));
    }

    private boolean releaseAllowed(CurrentAccessContext context, LotSummary lot) {
        if (!List.of("AVAILABLE", "DEPLETED").contains(lot.status())
                || !lot.expirationDate().isAfter(LocalDate.now(java.time.ZoneId.of("America/Lima")))) return false;
        var policy = db.catalog.findPhysicalValidationPolicy(tenant(context), workspace(context), uuid(lot.skuId()));
        if (policy.isEmpty() || !"ACTIVE".equals(policy.get().status())
                || policy.get().temperatureMin() != null || policy.get().temperatureMax() != null) return false;
        // HOLD returns lack receiving temperature evidence. Keep cold-chain, blocked and previously rejected lots out.
        return db.exists("""
            select 1 from warehouse.storage_zone z
            join warehouse.warehouse w on (w.tenant_id,w.workspace_id,w.id)=(z.tenant_id,z.workspace_id,z.warehouse_id)
            where z.tenant_id=? and z.workspace_id=? and z.id=? and z.status='ACTIVE' and w.status='ACTIVE'
              and z.temperature_min is null and z.temperature_max is null
              and not exists (select 1 from warehouse.inventory_lot l
                  where (l.tenant_id,l.workspace_id,l.zone_id)=(z.tenant_id,z.workspace_id,z.id)
                    and l.id=? and l.temperature_value is not null)
              and not exists (select 1 from warehouse.inventory_lot_disposition d
                  where d.tenant_id=z.tenant_id and d.workspace_id=z.workspace_id and d.lot_id=?
                    and d.disposition in ('WASTE','RETURN_TO_SUPPLIER'))
              and not exists (select 1 from warehouse.inventory_temperature_evaluation e
                  where e.tenant_id=z.tenant_id and e.workspace_id=z.workspace_id and e.lot_id=? and e.status='OPEN')
            """, tenant(context), workspace(context), uuid(lot.zoneId()), uuid(lot.id()), uuid(lot.id()), uuid(lot.id()));
    }

    private RowMapper<Receipt> receiptMapper(CurrentAccessContext context) {
        return (rs, row) -> {
            String status = rs.getString("status");
            boolean canRelease = "HOLD".equals(status) && releaseAllowed(context,
                    db.loadLot(context, rs.getObject("lot_id", UUID.class), false));
            return new Receipt(rs.getObject("id", UUID.class), rs.getObject("attempt_id", UUID.class),
                    rs.getObject("allocation_line_id", UUID.class), rs.getString("order_number"),
                    rs.getString("warehouse_name"), rs.getString("batch_number"), rs.getString("sku_code"),
                    rs.getBigDecimal("quantity"), rs.getString("unit"), status, rs.getLong("version"),
                    rs.getString("receive_reason"), rs.getTimestamp("received_at").toInstant(), canRelease,
                    rs.getString("disposition_reason"));
        };
    }

    private static Candidate candidate(ResultSet rs) throws SQLException {
        return new Candidate(rs.getObject("attempt_id", UUID.class), rs.getObject("allocation_line_id", UUID.class),
                rs.getString("order_number"), rs.getString("warehouse_name"), rs.getString("batch_number"),
                rs.getString("sku_code"), rs.getBigDecimal("maximum_quantity"), rs.getString("unit"));
    }

    private record ReturnBudget(Candidate candidate, UUID warehouseId) {}
}
