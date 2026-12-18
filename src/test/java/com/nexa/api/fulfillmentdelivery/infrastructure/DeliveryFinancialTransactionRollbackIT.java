package com.nexa.api.fulfillmentdelivery.infrastructure;

import com.nexa.api.support.NexaWorkflowIntegrationSupport;
import com.nexa.api.support.TenantFinancialAdjustmentFixtureConfiguration;
import com.nexa.api.support.TenantFinancialAdjustmentFixtureConfiguration.TenantFinancialAdjustmentFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Controlled transaction failure seam before final financial adjustment. */
@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(TenantFinancialAdjustmentFixtureConfiguration.class)
class DeliveryFinancialTransactionRollbackIT extends NexaWorkflowIntegrationSupport {
    @Autowired
    TenantFinancialAdjustmentFixture financialAdjustmentFixture;

    @Test
    void failureBeforeFinalFinancialAdjustmentRollsBackDeliveryResolutionAndOutbox() throws Exception {
        SalesOrderResource order = createConfirmedDirectOrder();
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        mockMvc.perform(post("/api/v1/receivables")
                        .header("Authorization", "Bearer " + owner)
                        .header("Idempotency-Key", "return-receivable-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subjectType\":\"SALES_ORDER\",\"subjectId\":\"" + order.id() + "\"}"))
                .andExpect(status().isCreated());
        ensureBackingWarehouseGrants(order.id());
        String warehouse = accessToken(WAREHOUSE_EMAIL, "PLATFORM");
        String logistics = accessToken(LOGISTICS_EMAIL, "PLATFORM");

        MvcResult allocated = mockMvc.perform(post("/api/v1/sales-orders/" + order.id() + "/fulfillments")
                        .header("Authorization", "Bearer " + warehouse)
                        .header("If-Match", order.etag())
                        .header("Idempotency-Key", "rollback-financial-start-" + UUID.randomUUID()))
                .andExpect(status().isCreated()).andReturn();
        String fulfillmentId = json(allocated).get("id").asText();
        String fulfillmentEtag = allocated.getResponse().getHeader("ETag");
        String lineId = json(allocated).get("lines").get(0).get("id").asText();
        String skuId = json(allocated).get("lines").get(0).get("skuId").asText();

        MvcResult picking = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/picking-starts")
                        .header("Authorization", "Bearer " + warehouse).header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "rollback-financial-picking-" + UUID.randomUUID()))
                .andExpect(status().isOk()).andReturn();
        fulfillmentEtag = picking.getResponse().getHeader("ETag");
        MvcResult picked = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/picking-confirmations")
                        .header("Authorization", "Bearer " + warehouse).header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "rollback-financial-pick-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lines\":[{\"fulfillmentLineId\":\"" + lineId
                                + "\",\"skuId\":\"" + skuId + "\",\"quantity\":1,\"unit\":\"UNIT\"}]}"))
                .andExpect(status().isOk()).andReturn();
        fulfillmentEtag = picked.getResponse().getHeader("ETag");
        MvcResult packed = transition(fulfillmentId, fulfillmentEtag, warehouse, "packing", "rollback-financial-pack-");
        fulfillmentEtag = packed.getResponse().getHeader("ETag");
        MvcResult staged = transition(fulfillmentId, fulfillmentEtag, warehouse, "staging", "rollback-financial-stage-");
        fulfillmentEtag = staged.getResponse().getHeader("ETag");
        MvcResult ready = transition(fulfillmentId, fulfillmentEtag, warehouse, "ready-for-dispatch", "rollback-financial-ready-");
        fulfillmentEtag = ready.getResponse().getHeader("ETag");
        var allocation = json(mockMvc.perform(get("/api/v1/fulfillments/" + fulfillmentId + "/physical-allocation")
                        .header("Authorization", "Bearer " + warehouse))
                .andExpect(status().isOk()).andReturn());
        MvcResult assignment = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/driver-assignments")
                        .header("Authorization", "Bearer " + logistics).header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "rollback-financial-assignment-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"responsibleMembershipId\":\"" + membershipId(LOGISTICS_EMAIL)
                                + "\",\"physicalAllocationId\":\"" + allocation.get("allocationId").asText()
                                + "\",\"physicalAllocationVersion\":" + allocation.get("version").asLong() + "}"))
                .andExpect(status().isOk()).andReturn();
        fulfillmentEtag = assignment.getResponse().getHeader("ETag");
        MvcResult outgoing = recordMatchingOutgoingCheck(fulfillmentId, warehouse, fulfillmentEtag,
                "rollback-financial-outgoing-" + UUID.randomUUID());
        String dispatchBody = "{\"physicalAllocationId\":\"" + allocation.get("allocationId").asText()
                + "\",\"physicalAllocationVersion\":" + allocation.get("version").asLong()
                + ",\"driverAssignmentId\":\"" + json(assignment).get("id").asText()
                + "\",\"driverAssignmentVersion\":" + json(assignment).get("fulfillmentVersion").asLong()
                + ",\"outgoingGoodsCheckId\":\"" + json(outgoing).get("id").asText() + "\"}";
        MvcResult handedOver = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/dispatches")
                        .header("Authorization", "Bearer " + logistics).header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "rollback-financial-dispatch-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON).content(dispatchBody))
                .andExpect(status().isOk()).andReturn();
        String deliveryId = json(handedOver).get("deliveryId").asText();

        MvcResult delivery = mockMvc.perform(get("/api/v1/deliveries/" + deliveryId)
                        .header("Authorization", "Bearer " + logistics))
                .andExpect(status().isOk()).andReturn();
        MvcResult transit = mockMvc.perform(post("/api/v1/deliveries/" + deliveryId + "/transit-starts")
                        .header("Authorization", "Bearer " + logistics).header("If-Match", delivery.getResponse().getHeader("ETag"))
                        .header("Idempotency-Key", "rollback-financial-transit-" + UUID.randomUUID()))
                .andExpect(status().isOk()).andReturn();
        String deliveryEtag = transit.getResponse().getHeader("ETag");
        UUID tenant = UUID.fromString(tenantId());
        UUID workspace = UUID.fromString(workspaceId());
        UUID deliveryUuid = UUID.fromString(deliveryId);
        UUID fulfillmentUuid = UUID.fromString(fulfillmentId);
        int attemptsBefore = tenantJdbc().queryForObject("select count(*) from logistics.delivery_attempt where tenant_id=? and workspace_id=? and delivery_id=?",
                Integer.class, tenant, workspace, deliveryUuid);
        String deliveryStatusBefore = tenantJdbc().queryForObject("select status from logistics.delivery where id=?", String.class, deliveryUuid);
        BigDecimal unresolvedBefore = tenantJdbc().queryForObject("select delivered_quantity + rejected_quantity + cancelled_quantity from logistics.fulfillment_line where fulfillment_id=?",
                BigDecimal.class, fulfillmentUuid);
        int outboxBefore = tenantJdbc().queryForObject("select count(*) from integration.outbox_event where tenant_id=? and workspace_id=? and aggregate_id=?",
                Integer.class, tenant, workspace, deliveryUuid);

        String path = "/api/v1/deliveries/" + deliveryId + "/attempts";
        String key = "rollback-financial-attempt-" + UUID.randomUUID();
        String refusal = "{\"outcome\":\"REFUSED\",\"failureReason\":\"Buyer refused\",\"lines\":[{\"fulfillmentLineId\":\""
                                + lineId + "\",\"skuId\":\"" + skuId
                                + "\",\"attemptedQuantity\":1,\"deliveredQuantity\":0,\"rejectedQuantity\":1,\"cancelledQuantity\":0,\"unit\":\"UNIT\"}]}";
        mockMvc.perform(post(path).header("Authorization", "Bearer " + logistics)
                        .header("If-Match", deliveryEtag).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(refusal.replace("rejectedQuantity\":1", "rejectedQuantity\":0")))
                .andExpect(status().is4xxClientError());
        financialAdjustmentFixture.failNextFinalAdjustment();
        mockMvc.perform(post(path).header("Authorization", "Bearer " + logistics)
                        .header("If-Match", deliveryEtag).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(refusal))
                .andExpect(status().isInternalServerError());

        assertThat(financialAdjustmentFixture.failureWasTriggered()).isTrue();
        assertThat(tenantJdbc().queryForObject("select count(*) from logistics.delivery_attempt where tenant_id=? and workspace_id=? and delivery_id=?",
                Integer.class, tenant, workspace, deliveryUuid)).isEqualTo(attemptsBefore);
        assertThat(tenantJdbc().queryForObject("select status from logistics.delivery where id=?", String.class, deliveryUuid))
                .isEqualTo(deliveryStatusBefore);
        assertThat(tenantJdbc().queryForObject("select delivered_quantity + rejected_quantity + cancelled_quantity from logistics.fulfillment_line where fulfillment_id=?",
                BigDecimal.class, fulfillmentUuid)).isEqualByComparingTo(unresolvedBefore);
        assertThat(tenantJdbc().queryForObject("select count(*) from integration.outbox_event where tenant_id=? and workspace_id=? and aggregate_id=?",
                Integer.class, tenant, workspace, deliveryUuid)).isEqualTo(outboxBefore);
        String holds = "select count(*) from logistics.delivery_event where delivery_id=? and event_type='RETURN_HOLD_REQUIRED'";
        assertThat(tenantJdbc().queryForObject(holds, Integer.class, deliveryUuid)).isZero();

        for (int retry = 0; retry < 2; retry++) {
            mockMvc.perform(post(path).header("Authorization", "Bearer " + logistics)
                            .header("If-Match", deliveryEtag).header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON).content(refusal))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(post(path).header("Authorization", "Bearer " + logistics)
                        .header("If-Match", deliveryEtag).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(refusal.replace("Buyer refused", "Different reason")))
                .andExpect(status().isConflict());
        assertThat(tenantJdbc().queryForObject(holds, Integer.class, deliveryUuid)).isEqualTo(1);
        assertThat(tenantJdbc().queryForObject("select sum(q.short_quantity) from logistics.delivery_quantity_outcome q "
                + "join logistics.delivery_event e on e.attempt_id=q.delivery_attempt_id and e.delivery_id=q.delivery_id "
                + "where e.delivery_id=? and e.event_type='RETURN_HOLD_REQUIRED' and q.final_resolution",
                BigDecimal.class, deliveryUuid)).isEqualByComparingTo("1");
        assertThat(tenantJdbc().queryForObject("select count(*) from payments.financial_adjustment where delivery_id=? "
                + "and source_type='FINAL_UNDELIVERED_QUANTITY'", Integer.class, deliveryUuid)).isEqualTo(1);

        UUID attemptId = tenantJdbc().queryForObject("""
                select id from logistics.delivery_attempt where tenant_id=? and workspace_id=? and delivery_id=?
                """, UUID.class, tenant, workspace, deliveryUuid);
        var shippedLine = allocation.path("lines").get(0);
        UUID sourceLot = UUID.fromString(shippedLine.path("lotId").asText());
        assertThat(tenantJdbc().queryForObject("""
                select count(*) from warehouse.delivery_return_expectation e
                join warehouse.delivery_return_attempt h using (attempt_id)
                where h.tenant_id=? and h.workspace_id=? and h.attempt_id=?
                """, Integer.class, tenant, workspace, attemptId)).isEqualTo(1);
        var stockBeforeInspection = stock(sourceLot);
        String returns = "/api/v1/inventory/delivery-returns";
        var hold = json(mockMvc.perform(post(returns).header("Authorization", "Bearer " + warehouse)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {"attemptId":"%s","allocationLineId":"%s","quantity":1,"reason":"Separately received"}
                            """.formatted(attemptId, shippedLine.path("physicalAllocationLineId").asText())))
                .andExpect(status().isCreated()).andReturn());
        assertThat(hold.path("status").asText()).isEqualTo("HOLD");
        assertThat(stock(sourceLot)).isEqualByComparingTo(stockBeforeInspection);

        // Set explicit synthetic inspection conditions. A cold SKU must stay held.
        tenantJdbc().update("update catalog_management.sellable_sku set temperature_min=1,temperature_max=8 where id=?",
                UUID.fromString(skuId));
        String dispositionPath = returns + "/" + hold.path("id").asText() + "/dispositions";
        String request = """
                {"decision":"RELEASE","reason":"Identified intact packaging and verified ambient storage conditions"}
                """;
        String releaseKey = UUID.randomUUID().toString();
        mockMvc.perform(post(dispositionPath).header("Authorization", "Bearer " + warehouse)
                        .header("Idempotency-Key", releaseKey).header("If-Match", "\"0\"")
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isConflict());
        assertThat(stock(sourceLot)).isEqualByComparingTo(stockBeforeInspection);

        // Configure an ambient lot in the disposable DB to exercise the alternative inspection result.
        tenantJdbc().update("update catalog_management.sellable_sku set temperature_min=null,temperature_max=null where id=?",
                UUID.fromString(skuId));
        tenantJdbc().update("update warehouse.inventory_lot set temperature_value=null where id=?", sourceLot);
        tenantJdbc().update("""
                update warehouse.storage_zone set temperature_min=null,temperature_max=null
                where id=(select zone_id from warehouse.inventory_lot where id=?)
                """, sourceLot);
        for (int retry = 0; retry < 2; retry++) {
            var released = json(mockMvc.perform(post(dispositionPath).header("Authorization", "Bearer " + warehouse)
                            .header("Idempotency-Key", releaseKey).header("If-Match", "\"0\"")
                            .contentType(MediaType.APPLICATION_JSON).content(request))
                    .andExpect(status().isOk()).andReturn());
            assertThat(released.path("status").asText()).isEqualTo("RELEASED");
        }
        assertThat(stock(sourceLot)).isEqualByComparingTo(stockBeforeInspection.add(BigDecimal.ONE));
    }

    private BigDecimal stock(UUID lotId) {
        return tenantJdbc().queryForObject("select stock_quantity from warehouse.inventory_lot where id=?",
                BigDecimal.class, lotId);
    }

    private MvcResult transition(String fulfillmentId, String etag, String token, String action, String keyPrefix) throws Exception {
        return mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/" + action)
                        .header("Authorization", "Bearer " + token).header("If-Match", etag)
                        .header("Idempotency-Key", keyPrefix + UUID.randomUUID()))
                .andExpect(status().isOk()).andReturn();
    }

    private MvcResult recordMatchingOutgoingCheck(String fulfillmentId, String token,
                                                   String fulfillmentEtag, String idempotencyKey) throws Exception {
        var allocation = json(mockMvc.perform(get("/api/v1/fulfillments/" + fulfillmentId + "/physical-allocation")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn());
        StringBuilder body = new StringBuilder("{\"physicalAllocationId\":\"")
                .append(allocation.get("allocationId").asText())
                .append("\",\"physicalAllocationVersion\":").append(allocation.get("version").asLong())
                .append(",\"observations\":[");
        for (int index = 0; index < allocation.get("lines").size(); index++) {
            var line = allocation.get("lines").get(index);
            if (index > 0) body.append(',');
            BigDecimal quantity = line.get("remainingQuantity").decimalValue();
            body.append("{\"physicalAllocationLineId\":\"").append(line.get("physicalAllocationLineId").asText())
                    .append("\",\"observedLotId\":")
                    .append(quantity.signum() == 0 ? "null" : "\"" + line.get("lotId").asText() + "\"")
                    .append(",\"observedQuantity\":").append(quantity.toPlainString()).append('}');
        }
        body.append("]}");
        return mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/outgoing-checks")
                        .header("Authorization", "Bearer " + token)
                        .header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isCreated()).andReturn();
    }

    private SalesOrderResource createConfirmedDirectOrder() throws Exception {
        ensureCommercialInventory();
        String sales = accessToken(SALES_EMAIL, "PLATFORM");
        MvcResult created = mockMvc.perform(post("/api/v1/direct-orders")
                        .header("Authorization", "Bearer " + sales)
                        .header("Idempotency-Key", "rollback-financial-order-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clientAccountId\":\"" + buyerClientAccountId()
                                + "\",\"priority\":\"NORMAL\",\"requestedDeliveryDate\":\"2099-12-31\","
                                + "\"deliveryProfileSnapshot\":\"Rollback delivery\",\"paymentOption\":\"IMMEDIATE\","
                                + "\"lines\":[{\"catalogItemId\":\"CAT-0002\",\"quantity\":1,\"unit\":\"UNIT\"}]}"))
                .andExpect(status().isCreated()).andReturn();
        return new SalesOrderResource(json(created).get("id").asText(), created.getResponse().getHeader("ETag"), sales);
    }

    private void ensureBackingWarehouseGrants(String salesOrderId) throws Exception {
        UUID tenant = UUID.fromString(tenantId());
        UUID workspace = UUID.fromString(workspaceId());
        var warehouseIds = tenantJdbc().query("select distinct p.warehouse_id from warehouse.inventory_backing b "
                        + "join sales.commercial_commitment c on c.id=b.commercial_commitment_id "
                        + "join warehouse.inventory_backing_line l on l.tenant_id=b.tenant_id and l.workspace_id=b.workspace_id and l.backing_id=b.id "
                        + "join warehouse.inventory_backing_position p on p.tenant_id=l.tenant_id and p.workspace_id=l.workspace_id and p.backing_line_id=l.id "
                        + "where b.tenant_id=? and b.workspace_id=? and c.sales_order_id=? and b.status='BACKED'",
                (rs, row) -> rs.getObject(1, UUID.class), tenant, workspace, UUID.fromString(salesOrderId));
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        for (UUID warehouseId : warehouseIds) {
            for (String target : List.of(membershipId(WAREHOUSE_EMAIL), membershipId(LOGISTICS_EMAIL))) {
                ensureWarehouseGrant(warehouseId, target, owner);
            }
        }
    }

    private void ensureWarehouseGrant(UUID warehouseId, String target, String owner) throws Exception {
        var grants = json(mockMvc.perform(get("/api/v1/warehouses/" + warehouseId + "/access-grants")
                        .header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk()).andReturn());
        for (var grant : grants) {
            if (!target.equals(grant.path("membershipId").asText())) continue;
            if ("ACTIVE".equals(grant.path("status").asText())) return;
            mockMvc.perform(post("/api/v1/warehouses/" + warehouseId + "/access-grants")
                            .header("Authorization", "Bearer " + owner)
                            .header("If-Match", "\"" + grant.path("version").asLong() + "\"")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"membershipId\":\"" + target + "\"}"))
                    .andExpect(status().isOk());
            return;
        }
        mockMvc.perform(post("/api/v1/warehouses/" + warehouseId + "/access-grants")
                        .header("Authorization", "Bearer " + owner).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"membershipId\":\"" + target + "\"}"))
                .andExpect(status().isOk());
    }
}
