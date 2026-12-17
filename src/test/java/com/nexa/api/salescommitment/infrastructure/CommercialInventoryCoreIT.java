package com.nexa.api.salescommitment.infrastructure;

import com.nexa.api.support.NexaWorkflowIntegrationSupport;
import com.nexa.api.salescommitment.application.salesorder.port.SalesOrderUseCase;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import com.nexa.api.salescommitment.tenantdatabase.TenantSalesCommitmentCompositionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** v0.14 commercial, inventory backing, credit and idempotency gates. */
@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
@Import(CommercialInventoryCoreIT.ExpiryClockConfiguration.class)
class CommercialInventoryCoreIT extends NexaWorkflowIntegrationSupport {

    @Autowired
    private MutableTenantSalesTime integrationTime;

    @Autowired
    private ConversionRollbackFailures rollbackFailures;

    @BeforeEach
    void resetIntegrationTime() {
        integrationTime.set(Clock.systemUTC().instant());
    }

    @Test
    void directOrderConfirmsWithoutSyntheticPurchaseRequestAndReplaysExactly() throws Exception {
        ensureCommercialInventory();
        String sales = accessToken(SALES_EMAIL, "PLATFORM");
        String key = "direct-confirm-" + uuid();
        String body = directBody("IMMEDIATE", "2");

        MvcResult created = directOrder(sales, key, body)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.originType").value("DIRECT_ORDER"))
                .andReturn();
        String orderId = json(created).get("id").asText();

        MvcResult replay = directOrder(sales, key, body)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(orderId))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andReturn();

        directOrder(sales, key, directBody("IMMEDIATE", "3"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_PAYLOAD_CONFLICT"));

        UUID order = UUID.fromString(orderId);
        String commitmentId = tenantJdbc().queryForObject(
                "select commercial_commitment_id::text from sales.sales_order where tenant_id=?::uuid and workspace_id=?::uuid and id=?",
                String.class, tenantId(), workspaceId(), order);
        assertThat(tenantJdbc().queryForObject("select source_purchase_request_id from sales.sales_order where id=?", Object.class, order)).isNull();
        assertThat(tenantJdbc().queryForObject("select order_source from sales.sales_order where id=?", String.class, order)).isEqualTo("DIRECT_ORDER");
        assertThat(tenantJdbc().queryForObject("select origin_type from sales.sales_order where id=?", String.class, order)).isEqualTo("DIRECT_ORDER");
        assertThat(tenantJdbc().queryForObject("select status from sales.commercial_commitment where id=?", String.class, UUID.fromString(commitmentId))).isEqualTo("CONVERTED");
        assertThat(tenantJdbc().queryForObject("select count(*) from warehouse.inventory_backing where commercial_commitment_id=? and status='BACKED'", Integer.class, UUID.fromString(commitmentId))).isEqualTo(1);
        assertThat(tenantJdbc().queryForObject("select count(*) from integration.outbox_event where event_type='SALES_ORDER_CONFIRMED' and aggregate_id=?", Integer.class, order)).isEqualTo(1);
        assertThat(json(replay).get("id").asText()).isEqualTo(orderId);
    }

    @Test
    void canonicalFulfillmentCarriesPhysicalLotLineageIntoDeliveryTemperatureEvidence() throws Exception {
        ensureCommercialInventory();
        String sales = accessToken(SALES_EMAIL, "PLATFORM");
        String warehouse = accessToken(WAREHOUSE_EMAIL, "PLATFORM");
        String logistics = accessToken(LOGISTICS_EMAIL, "PLATFORM");
        MvcResult order = directOrder(sales, "canonical-fulfillment-" + uuid(), directBody("IMMEDIATE", "2"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andReturn();
        String orderId = json(order).get("id").asText();

        MvcResult allocated = mockMvc.perform(post("/api/v1/sales-orders/" + orderId + "/fulfillments")
                        .header("Authorization", "Bearer " + warehouse)
                        .header("If-Match", order.getResponse().getHeader("ETag"))
                        .header("Idempotency-Key", "canonical-start-" + uuid()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ALLOCATED"))
                .andReturn();
        String fulfillmentId = json(allocated).get("id").asText();
        String fulfillmentEtag = allocated.getResponse().getHeader("ETag");
        String fulfillmentLineId = json(allocated).get("lines").get(0).get("id").asText();
        String skuId = json(allocated).get("lines").get(0).get("skuId").asText();
        UUID lotId = tenantJdbc().queryForObject(
                "select l.lot_id from warehouse.physical_allocation_line l "
                        + "join logistics.fulfillment f on f.tenant_id=l.tenant_id and f.workspace_id=l.workspace_id "
                        + "and f.physical_allocation_id=l.physical_allocation_id where f.id=?",
                UUID.class, UUID.fromString(fulfillmentId));
        assertThat(lotId).isNotNull();

        MvcResult picking = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/picking-starts")
                        .header("Authorization", "Bearer " + warehouse)
                        .header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "canonical-picking-start-" + uuid()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKING"))
                .andReturn();
        fulfillmentEtag = picking.getResponse().getHeader("ETag");

        MvcResult picked = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/picking-confirmations")
                        .header("Authorization", "Bearer " + warehouse)
                        .header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "canonical-picking-confirm-" + uuid())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lines\":[{\"fulfillmentLineId\":\"" + fulfillmentLineId
                                + "\",\"skuId\":\"" + skuId + "\",\"quantity\":2,\"unit\":\"UNIT\"}] }"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED"))
                .andReturn();
        fulfillmentEtag = picked.getResponse().getHeader("ETag");

        MvcResult packed = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/packing")
                        .header("Authorization", "Bearer " + warehouse)
                        .header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "canonical-pack-" + uuid()))
                .andExpect(status().isOk()).andReturn();
        fulfillmentEtag = packed.getResponse().getHeader("ETag");
        MvcResult staged = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/staging")
                        .header("Authorization", "Bearer " + warehouse)
                        .header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "canonical-stage-" + uuid()))
                .andExpect(status().isOk()).andReturn();
        fulfillmentEtag = staged.getResponse().getHeader("ETag");
        MvcResult ready = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/ready-for-dispatch")
                        .header("Authorization", "Bearer " + warehouse)
                        .header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "canonical-ready-" + uuid()))
                .andExpect(status().isOk()).andReturn();
        fulfillmentEtag = ready.getResponse().getHeader("ETag");

        var allocation = json(mockMvc.perform(get("/api/v1/fulfillments/" + fulfillmentId + "/physical-allocation")
                        .header("Authorization", "Bearer " + warehouse))
                .andExpect(status().isOk()).andReturn());
        ensureWarehouseGrant(accessToken(OWNER_EMAIL, "PLATFORM"),
                UUID.fromString(allocation.get("lines").get(0).get("warehouseId").asText()),
                membershipId(LOGISTICS_EMAIL));
        logistics = accessToken(LOGISTICS_EMAIL, "PLATFORM");
        MvcResult assignment = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/driver-assignments")
                        .header("Authorization", "Bearer " + logistics).header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "canonical-assignment-" + uuid())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"responsibleMembershipId\":\"" + membershipId(LOGISTICS_EMAIL)
                                + "\",\"physicalAllocationId\":\"" + allocation.get("allocationId").asText()
                                + "\",\"physicalAllocationVersion\":" + allocation.get("version").asLong() + "}"))
                .andExpect(status().isOk()).andReturn();
        fulfillmentEtag = assignment.getResponse().getHeader("ETag");
        var allocationLine = allocation.get("lines").get(0);
        MvcResult outgoing = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/outgoing-checks")
                        .header("Authorization", "Bearer " + warehouse).header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "canonical-outgoing-" + uuid())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"physicalAllocationId\":\"" + allocation.get("allocationId").asText()
                                + "\",\"physicalAllocationVersion\":" + allocation.get("version").asLong()
                                + ",\"observations\":[{\"physicalAllocationLineId\":\""
                                + allocationLine.get("physicalAllocationLineId").asText() + "\",\"observedLotId\":\""
                                + allocationLine.get("lotId").asText() + "\",\"observedQuantity\":"
                                + allocationLine.get("remainingQuantity").asText() + "}]}"))
                .andExpect(status().isCreated()).andReturn();
        String dispatchBody = "{\"physicalAllocationId\":\"" + allocation.get("allocationId").asText()
                + "\",\"physicalAllocationVersion\":" + allocation.get("version").asLong()
                + ",\"driverAssignmentId\":\"" + json(assignment).get("id").asText()
                + "\",\"driverAssignmentVersion\":" + json(assignment).get("fulfillmentVersion").asLong()
                + ",\"outgoingGoodsCheckId\":\"" + json(outgoing).get("id").asText() + "\"}";

        MvcResult dispatched = mockMvc.perform(post("/api/v1/fulfillments/" + fulfillmentId + "/dispatches")
                        .header("Authorization", "Bearer " + logistics)
                        .header("If-Match", fulfillmentEtag)
                        .header("Idempotency-Key", "canonical-dispatch-" + uuid())
                        .contentType(MediaType.APPLICATION_JSON).content(dispatchBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HANDED_OVER"))
                .andReturn();
        String deliveryId = json(dispatched).get("deliveryId").asText();
        assertThat(tenantJdbc().queryForObject("select count(*) from logistics.fulfillment where sales_order_id=?", Integer.class,
                UUID.fromString(orderId))).isEqualTo(1);
        assertThat(tenantJdbc().queryForObject("select count(*) from logistics.delivery where fulfillment_id=?", Integer.class,
                UUID.fromString(fulfillmentId))).isEqualTo(1);

        MvcResult delivery = mockMvc.perform(get("/api/v1/deliveries/" + deliveryId)
                        .header("Authorization", "Bearer " + logistics))
                .andExpect(status().isOk())
                .andReturn();
        MvcResult inTransit = mockMvc.perform(post("/api/v1/deliveries/" + deliveryId + "/transit-starts")
                        .header("Authorization", "Bearer " + logistics)
                        .header("If-Match", delivery.getResponse().getHeader("ETag"))
                        .header("Idempotency-Key", "canonical-transit-" + uuid()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_TRANSIT"))
                .andReturn();

        UUID deliveryUuid = UUID.fromString(deliveryId);
        UUID tenant = UUID.fromString(tenantId());
        UUID workspace = UUID.fromString(workspaceId());
        configureAllocatedLotTemperatureRange(UUID.fromString(fulfillmentId), lotId);
        int temperatureEvidenceBefore = tenantJdbc().queryForObject(
                "select count(*) from logistics.temperature_evidence where tenant_id=? and workspace_id=? and delivery_id=?",
                Integer.class, tenant, workspace, deliveryUuid);
        int deliveryEventsBefore = tenantJdbc().queryForObject(
                "select count(*) from logistics.delivery_event where tenant_id=? and workspace_id=? and delivery_id=?",
                Integer.class, tenant, workspace, deliveryUuid);
        UUID logisticsMembership = UUID.fromString(membershipId(LOGISTICS_EMAIL));
        int temperatureCommandsBefore = tenantJdbc().queryForObject(
                "select count(*) from logistics.delivery_command_idempotency where tenant_id=? and workspace_id=? "
                        + "and actor_membership_id=? and operation='TEMPERATURE'",
                Integer.class, tenant, workspace, logisticsMembership);
        long deliveryVersionBefore = tenantJdbc().queryForObject(
                "select version from logistics.delivery where tenant_id=? and workspace_id=? and id=?",
                Long.class, tenant, workspace, deliveryUuid);
        String outOfRangeKey = "canonical-temperature-out-of-range-" + uuid();
        mockMvc.perform(post("/api/v1/deliveries/" + deliveryId + "/temperature-evidence")
                        .header("Authorization", "Bearer " + logistics)
                        .header("If-Match", inTransit.getResponse().getHeader("ETag"))
                        .header("Idempotency-Key", outOfRangeKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lotId\":\"" + lotId + "\",\"temperatureCelsius\":21,\"unit\":\"CELSIUS\",\"source\":\"MANUAL\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TEMPERATURE_OUT_OF_RANGE_BACKEND_CONTRACT_GAP"));
        assertThat(tenantJdbc().queryForObject(
                "select count(*) from logistics.temperature_evidence where tenant_id=? and workspace_id=? and delivery_id=?",
                Integer.class, tenant, workspace, deliveryUuid)).isEqualTo(temperatureEvidenceBefore);
        assertThat(tenantJdbc().queryForObject(
                "select version from logistics.delivery where tenant_id=? and workspace_id=? and id=?",
                Long.class, tenant, workspace, deliveryUuid)).isEqualTo(deliveryVersionBefore);
        assertThat(tenantJdbc().queryForObject(
                "select status from logistics.delivery where tenant_id=? and workspace_id=? and id=?",
                String.class, tenant, workspace, deliveryUuid)).isEqualTo("IN_TRANSIT");
        assertThat(tenantJdbc().queryForObject(
                "select count(*) from logistics.delivery_event where tenant_id=? and workspace_id=? and delivery_id=?",
                Integer.class, tenant, workspace, deliveryUuid)).isEqualTo(deliveryEventsBefore);
        assertThat(tenantJdbc().queryForObject(
                "select count(*) from logistics.delivery_command_idempotency where tenant_id=? and workspace_id=? "
                        + "and actor_membership_id=? and operation='TEMPERATURE'",
                Integer.class, tenant, workspace, logisticsMembership)).isEqualTo(temperatureCommandsBefore);
        assertThat(tenantJdbc().queryForObject(
                "select count(*) from logistics.delivery_command_idempotency where tenant_id=? and workspace_id=? "
                        + "and actor_membership_id=? and operation='TEMPERATURE' and idempotency_key=?",
                Integer.class, tenant, workspace, logisticsMembership, outOfRangeKey)).isZero();

        MvcResult evidence = mockMvc.perform(post("/api/v1/deliveries/" + deliveryId + "/temperature-evidence")
                        .header("Authorization", "Bearer " + logistics)
                        .header("If-Match", inTransit.getResponse().getHeader("ETag"))
                        .header("Idempotency-Key", "canonical-temperature-" + uuid())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lotId\":\"" + lotId + "\",\"temperatureCelsius\":5,\"unit\":\"CELSIUS\","
                                + "\"source\":\"MANUAL\",\"evidenceMetadata\":\"In-range transit reading\","
                                + "\"recordedAt\":\"" + Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.lotId").value(lotId.toString()))
                .andReturn();

        UUID evidenceId = UUID.fromString(json(evidence).get("id").asText());
        String expectedTemperatureStatus = tenantJdbc().queryForObject(
                "select case when z.temperature_min is null or z.temperature_max is null then 'UNKNOWN' "
                        + "when ? between z.temperature_min and z.temperature_max then 'WITHIN_RANGE' "
                        + "else 'OUT_OF_RANGE' end from logistics.fulfillment f "
                        + "join warehouse.physical_allocation_line l on l.tenant_id=f.tenant_id and l.workspace_id=f.workspace_id "
                        + "and l.physical_allocation_id=f.physical_allocation_id and l.lot_id=? "
                        + "join warehouse.storage_zone z on z.tenant_id=l.tenant_id and z.workspace_id=l.workspace_id "
                        + "and z.warehouse_id=l.warehouse_id and z.id=l.zone_id where f.id=?",
                String.class, BigDecimal.valueOf(5), lotId, UUID.fromString(fulfillmentId));
        assertThat(json(evidence).get("status").asText()).isEqualTo(expectedTemperatureStatus);
        assertThat(json(evidence).get("status").asText()).isEqualTo("WITHIN_RANGE");
        assertThat(tenantJdbc().queryForObject("select lot_id from logistics.temperature_evidence where id=?", UUID.class, evidenceId))
                .isEqualTo(lotId);
        assertThat(tenantJdbc().queryForObject("select subject_type from logistics.temperature_evidence where id=?", String.class, evidenceId))
                .isEqualTo("DELIVERY");
        assertThat(tenantJdbc().queryForObject("select subject_id from logistics.temperature_evidence where id=?", UUID.class, evidenceId))
                .isEqualTo(deliveryUuid);
    }

    @Test
    void creditLineConfirmationPostsReceivableAndConsumesReservation() throws Exception {
        ensureBuyerCreditAccountConfigured();
        ensureCommercialInventory();
        String sales = accessToken(SALES_EMAIL, "PLATFORM");
        MvcResult created = directOrder(sales, "direct-credit-success-" + uuid(), directBody("CREDIT_LINE", "1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andReturn();
        UUID order = UUID.fromString(json(created).get("id").asText());

        UUID receivable = tenantJdbc().queryForObject("select id from payments.receivable where tenant_id=?::uuid and workspace_id=?::uuid and subject_type='SALES_ORDER' and subject_id=?", UUID.class, tenantId(), workspaceId(), order);
        assertThat(receivable).isNotNull();
        assertThat(tenantJdbc().queryForObject("select status from payments.credit_reservation where tenant_id=?::uuid and workspace_id=?::uuid and sales_order_id=?", String.class, tenantId(), workspaceId(), order)).isEqualTo("CONSUMED");
        assertThat(tenantJdbc().queryForObject("select count(*) from integration.outbox_event where tenant_id=?::uuid and workspace_id=?::uuid and event_type='RECEIVABLE_CREATED' and aggregate_id=?", Integer.class, tenantId(), workspaceId(), receivable)).isEqualTo(1);

        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String cancelKey = "credit-cancel-" + uuid();
        for (int attempt = 0; attempt < 2; attempt++) {
            mockMvc.perform(post("/api/v1/sales-orders/" + order + "/cancellations")
                            .header("Authorization", "Bearer " + owner)
                            .header("If-Match", created.getResponse().getHeader("ETag"))
                            .header("Idempotency-Key", cancelKey))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        }
        assertThat(tenantJdbc().queryForObject("select status from payments.receivable where id=?",
                String.class, receivable)).isEqualTo("VOID");
        assertThat(tenantJdbc().queryForObject("select count(*) from payments.financial_adjustment a "
                + "join payments.financial_ledger_entry l on l.financial_adjustment_id=a.id "
                + "where a.source_type='UNPAID_ORDER_CANCELLATION' and a.receivable_id=? and a.outstanding_amount=0", Integer.class, receivable)).isEqualTo(1);
        assertThat(tenantJdbc().queryForObject("select count(*) from payments.refund_credit_obligation "
                + "where sales_order_id=?", Integer.class, order)).isZero();
        String buyer = accessToken(BUYER_EMAIL, "PORTAL");
        var voided = mockMvc.perform(get("/api/v1/receivables/" + receivable)
                        .header("Authorization", "Bearer " + buyer))
                .andExpect(status().isOk()).andReturn();
        assertThat(json(voided).get("remaining").decimalValue()).isEqualByComparingTo("0");
        mockMvc.perform(post("/api/v1/receivables/" + receivable + "/bank-transfer-payments")
                        .header("Authorization", "Bearer " + buyer)
                        .header("Idempotency-Key", "void-transfer-" + uuid())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reference\":\"VOIDED\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void purchaseRequestCreditLineTransfersReservationAndPostsReceivableOnConfirmation() throws Exception {
        ensureBuyerCreditAccountConfigured();
        ensureCommercialInventory();
        String buyer = accessToken(BUYER_EMAIL, "PORTAL");
        MvcResult created = mockMvc.perform(post("/api/v1/purchase-requests")
                        .header("Authorization", "Bearer " + buyer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentOption\":\"CREDIT_LINE\",\"requestedDeliveryDate\":\"2099-12-31\",\"deliveryProfileSnapshot\":\"Credit PR\",\"lines\":[{\"catalogItemId\":\"CAT-0002\",\"quantity\":1,\"unit\":\"UNIT\"}] }"))
                .andExpect(status().isCreated()).andReturn();
        String requestId = json(created).get("id").asText();
        MvcResult submitted = mockMvc.perform(post("/api/v1/purchase-requests/" + requestId + "/submissions")
                        .header("Authorization", "Bearer " + buyer)
                        .header("If-Match", created.getResponse().getHeader("ETag"))
                        .header("Idempotency-Key", "credit-pr-submit-" + uuid()))
                .andExpect(status().isOk()).andReturn();
        String sales = accessToken(SALES_EMAIL, "PLATFORM");
        MvcResult reviewed = mockMvc.perform(post("/api/v1/purchase-requests/" + requestId + "/reviews")
                        .header("Authorization", "Bearer " + sales)
                        .header("If-Match", submitted.getResponse().getHeader("ETag")))
                .andExpect(status().isOk()).andReturn();
        MvcResult approved = mockMvc.perform(post("/api/v1/purchase-requests/" + requestId + "/approvals")
                        .header("Authorization", "Bearer " + sales)
                        .header("If-Match", reviewed.getResponse().getHeader("ETag")))
                .andExpect(status().isOk()).andReturn();
        MvcResult converted = mockMvc.perform(post("/api/v1/purchase-requests/" + requestId + "/order-conversions")
                        .header("Authorization", "Bearer " + sales)
                        .header("If-Match", approved.getResponse().getHeader("ETag"))
                        .header("Idempotency-Key", "credit-pr-convert-" + uuid())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated()).andReturn();
        String orderId = json(converted).get("id").asText();
        MvcResult confirmed = mockMvc.perform(post("/api/v1/sales-orders/" + orderId + "/confirmations")
                        .header("Authorization", "Bearer " + sales)
                        .header("If-Match", converted.getResponse().getHeader("ETag")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andReturn();

        UUID order = UUID.fromString(orderId);
        UUID receivable = tenantJdbc().queryForObject("select id from payments.receivable where tenant_id=?::uuid and workspace_id=?::uuid and subject_type='SALES_ORDER' and subject_id=?", UUID.class, tenantId(), workspaceId(), order);
        assertThat(receivable).isNotNull();
        assertThat(tenantJdbc().queryForObject("select status from payments.credit_reservation where tenant_id=?::uuid and workspace_id=?::uuid and purchase_request_id=?", String.class, tenantId(), workspaceId(), UUID.fromString(requestId))).isEqualTo("CONSUMED");
        assertThat(tenantJdbc().queryForObject("select status from payments.credit_reservation where tenant_id=?::uuid and workspace_id=?::uuid and sales_order_id=?", String.class, tenantId(), workspaceId(), order)).isEqualTo("CONSUMED");
        assertThat(json(confirmed).get("status").asText()).isEqualTo("CONFIRMED");
    }

    @Test
    void conversionAtOrAfterExpiryReleasesBackingAndMarksCommitmentExpired() throws Exception {
        PurchaseRequestResource request = createApprovedPurchaseRequest();
        UUID requestId = UUID.fromString(request.id());
        String key = "expired-convert-" + uuid();
        Instant expiresAt = tenantJdbc().queryForObject(
                "select expires_at from sales.purchase_request where tenant_id=?::uuid and workspace_id=?::uuid and id=?",
                Instant.class, tenantId(), workspaceId(), requestId);
        assertThat(expiresAt).isNotNull().isAfter(integrationTime.instant());
        integrationTime.set(expiresAt.plusMillis(1));

        mockMvc.perform(post("/api/v1/purchase-requests/" + request.id() + "/order-conversions")
                        .header("Authorization", "Bearer " + request.salesToken())
                        .header("If-Match", request.etag())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PURCHASE_REQUEST_EXPIRED"));

        UUID commitment = tenantJdbc().queryForObject("select id from sales.commercial_commitment where tenant_id=?::uuid and workspace_id=?::uuid and purchase_request_id=?", UUID.class, tenantId(), workspaceId(), requestId);
        assertThat(tenantJdbc().queryForObject("select status from sales.purchase_request where id=?", String.class, requestId)).isEqualTo("EXPIRED");
        assertThat(tenantJdbc().queryForObject("select status from sales.commercial_commitment where id=?", String.class, commitment)).isEqualTo("EXPIRED");
        assertThat(tenantJdbc().queryForObject("select status from warehouse.inventory_backing where commercial_commitment_id=?", String.class, commitment)).isEqualTo("RELEASED");
        assertThat(tenantJdbc().queryForObject("select count(*) from sales.idempotency_record where tenant_id=?::uuid "
                + "and workspace_id=?::uuid and operation='purchase-request-order-conversion' and idempotency_key=?",
                Integer.class, tenantId(), workspaceId(), key)).isZero();
        assertThat(tenantJdbc().queryForObject("select count(*) from sales.sales_order where source_purchase_request_id=?",
                Integer.class, requestId)).isZero();
    }

    @Test
    void conversionRollsBackAllWritesWhenCallbackFailsAfterPersistence() throws Exception {
        PurchaseRequestResource request = createApprovedPurchaseRequest();
        UUID requestId = UUID.fromString(request.id());
        String key = "conversion-rollback-" + uuid();
        UUID commitment = tenantJdbc().queryForObject(
                "select id from sales.commercial_commitment where tenant_id=?::uuid and workspace_id=?::uuid and purchase_request_id=?",
                UUID.class, tenantId(), workspaceId(), requestId);
        String requestStatus = tenantJdbc().queryForObject(
                "select status from sales.purchase_request where tenant_id=?::uuid and workspace_id=?::uuid and id=?",
                String.class, tenantId(), workspaceId(), requestId);
        long requestVersion = tenantJdbc().queryForObject(
                "select version from sales.purchase_request where tenant_id=?::uuid and workspace_id=?::uuid and id=?",
                Long.class, tenantId(), workspaceId(), requestId);
        String backingStatus = tenantJdbc().queryForObject(
                "select status from warehouse.inventory_backing where commercial_commitment_id=? order by requested_at,id limit 1",
                String.class, commitment);
        rollbackFailures.arm(key);
        try {
            mockMvc.perform(post("/api/v1/purchase-requests/" + request.id() + "/order-conversions")
                            .header("Authorization", "Bearer " + request.salesToken())
                            .header("If-Match", request.etag())
                            .header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isInternalServerError());
            assertThat(rollbackFailures.isArmed()).isFalse();
        } finally {
            rollbackFailures.clear(key);
        }

        assertThat(tenantJdbc().queryForObject("select status from sales.purchase_request where id=?", String.class, requestId))
                .isEqualTo(requestStatus);
        assertThat(tenantJdbc().queryForObject("select version from sales.purchase_request where id=?", Long.class, requestId))
                .isEqualTo(requestVersion);
        assertThat(tenantJdbc().queryForObject("select status from sales.commercial_commitment where id=?", String.class, commitment))
                .isEqualTo("ACTIVE");
        assertThat(tenantJdbc().queryForObject("select status from warehouse.inventory_backing where commercial_commitment_id=? order by requested_at,id limit 1", String.class, commitment))
                .isEqualTo(backingStatus);
        assertThat(tenantJdbc().queryForObject("select count(*) from sales.sales_order where source_purchase_request_id=?", Integer.class, requestId))
                .isZero();
        assertThat(tenantJdbc().queryForObject("select count(*) from sales.purchase_request_event where purchase_request_id=? and event_type='CONVERTED'", Integer.class, requestId))
                .isZero();
        assertThat(tenantJdbc().queryForObject("select count(*) from sales.idempotency_record where tenant_id=?::uuid and workspace_id=?::uuid and operation='purchase-request-order-conversion' and idempotency_key=?", Integer.class, tenantId(), workspaceId(), key))
                .isZero();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ExpiryClockConfiguration {
        @Bean
        ConversionRollbackFailures conversionRollbackFailures() {
            return new ConversionRollbackFailures();
        }

        @Bean
        MutableTenantSalesTime mutableTenantSalesTime() {
            return new MutableTenantSalesTime(Clock.systemUTC().instant());
        }

        @Bean
        @Primary
        TenantSalesCommitmentCompositionFactory expiryClockTenantSalesCommitmentFactory(
                TenantSalesCommitmentCompositionFactoryAdapter delegate, MutableTenantSalesTime integrationTime,
                ConversionRollbackFailures rollbackFailures) {
            return (tenantJdbc, bindings) -> {
                var composition = delegate.bindTo(tenantJdbc,
                        new TenantSalesCommitmentCompositionFactory.Bindings(bindings.customerAccounts(),
                            bindings.customerAddresses(), bindings.sellableSkus(), bindings.creditExposure(),
                            bindings.catalogItemSnapshots(), bindings.creditReservations(), bindings.warehouses(),
                            bindings.inventoryBacking(), bindings.walletReservations(), bindings.paymentConfirmations(),
                            bindings.receivables(), bindings.financialAdjustments(), bindings.canonicalOutbox(),
                            bindings.changeFeed(), bindings.maps(), integrationTime.clock(), bindings.objectMapper(),
                            bindings.walletTenderEnabled(), bindings.walletRefundBalances()));
                SalesOrderUseCase.TenantQueries underlying = composition.salesOrders();
                SalesOrderUseCase.TenantQueries failureInjected = (SalesOrderUseCase.TenantQueries) Proxy.newProxyInstance(
                        SalesOrderUseCase.TenantQueries.class.getClassLoader(),
                        new Class<?>[] { SalesOrderUseCase.TenantQueries.class },
                        (proxy, method, arguments) -> {
                            try {
                                Object result = method.invoke(underlying, arguments);
                                if ("convert".equals(method.getName()) && arguments != null
                                        && arguments.length == 5 && rollbackFailures.failAfter(arguments[3].toString())) {
                                    throw new IllegalStateException("injected failure after conversion persistence");
                                }
                                return result;
                            } catch (InvocationTargetException invocation) {
                                throw invocation.getCause();
                            }
                        });
                return new TenantSalesCommitmentCompositionFactory.Composition(composition.purchaseRequestDrafts(),
                        composition.purchaseRequests(), failureInjected, composition.approvedWorkflowConversion(),
                        composition.directOrders(), composition.manualSalesOrders(),
                        composition.manualSalesOrderDrafts(), composition.fieldPurchaseRequestSubmissions());
            };
        }
    }

    static final class ConversionRollbackFailures {
        private final AtomicReference<String> armedKey = new AtomicReference<>();

        void arm(String key) {
            if (!armedKey.compareAndSet(null, key)) {
                throw new IllegalStateException("A conversion rollback failure is already armed");
            }
        }

        boolean failAfter(String key) {
            String armed = armedKey.get();
            return armed != null && armed.equals(key) && armedKey.compareAndSet(armed, null);
        }

        boolean isArmed() {
            return armedKey.get() != null;
        }

        void clear(String key) {
            armedKey.compareAndSet(key, null);
        }
    }

    static final class MutableTenantSalesTime {
        private final AtomicReference<Instant> currentInstant;
        private final Clock clock;

        MutableTenantSalesTime(Instant initialInstant) {
            currentInstant = new AtomicReference<>(initialInstant);
            clock = new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneId.of("UTC");
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return new MutableZoneClock(currentInstant, zone);
                }

                @Override
                public Instant instant() {
                    return currentInstant.get();
                }
            };
        }

        Clock clock() {
            return clock;
        }

        Instant instant() {
            return currentInstant.get();
        }

        void set(Instant instant) {
            currentInstant.set(instant);
        }
    }

    private static final class MutableZoneClock extends Clock {
        private final AtomicReference<Instant> currentInstant;
        private final ZoneId zone;

        private MutableZoneClock(AtomicReference<Instant> currentInstant, ZoneId zone) {
            this.currentInstant = currentInstant;
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableZoneClock(currentInstant, zone);
        }

        @Override
        public Instant instant() {
            return currentInstant.get();
        }
    }

    @Test
    void prepaidDirectOrderStaysPendingUntilPaymentConfirmation() throws Exception {
        ensureCommercialInventory();
        String sales = accessToken(SALES_EMAIL, "PLATFORM");
        MvcResult pending = directOrder(sales, "direct-prepaid-" + uuid(), directBody("PREPAID", "1"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn();
        UUID order = UUID.fromString(json(pending).get("id").asText());
        UUID commitment = tenantJdbc().queryForObject("select commercial_commitment_id from sales.sales_order where id=?", UUID.class, order);

        mockMvc.perform(post("/api/v1/sales-orders/" + order + "/confirmations")
                        .header("Authorization", "Bearer " + sales)
                        .header("If-Match", pending.getResponse().getHeader("ETag")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAYMENT_REQUIRED"));
        assertThat(tenantJdbc().queryForObject("select status from sales.sales_order where id=?", String.class, order)).isEqualTo("PENDING");
        assertThat(tenantJdbc().queryForObject("select status from sales.commercial_commitment where id=?", String.class, commitment)).isEqualTo("ACTIVE");

        try (var assignment = assignBuyerToSales()) {
            mockMvc.perform(post("/api/v1/sales-orders/" + order + "/cancellations")
                            .header("Authorization", "Bearer " + sales)
                            .header("If-Match", pending.getResponse().getHeader("ETag"))
                            .header("Idempotency-Key", "direct-prepaid-cancel-" + uuid()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("CANCELLED"));
        }
        assertThat(tenantJdbc().queryForObject("select status from sales.commercial_commitment where id=?", String.class, commitment)).isEqualTo("RELEASED");
        assertThat(tenantJdbc().queryForObject("select status from warehouse.inventory_backing where commercial_commitment_id=?", String.class, commitment)).isEqualTo("RELEASED");
    }

    @Test
    void insufficientSellableAvailabilityRollsBackCommitmentOrderBackingAndOutbox() throws Exception {
        ensureCommercialInventory();
        String sales = accessToken(SALES_EMAIL, "PLATFORM");
        String tenant = tenantId();
        String workspace = workspaceId();
        int commitmentsBefore = tenantJdbc().queryForObject("select count(*) from sales.commercial_commitment where tenant_id=?::uuid and workspace_id=?::uuid and origin_type='DIRECT_ORDER'", Integer.class, tenant, workspace);
        int ordersBefore = tenantJdbc().queryForObject("select count(*) from sales.sales_order where tenant_id=?::uuid and workspace_id=?::uuid and order_source='DIRECT_ORDER'", Integer.class, tenant, workspace);
        int backingBefore = tenantJdbc().queryForObject("select count(*) from warehouse.inventory_backing where tenant_id=?::uuid and workspace_id=?::uuid", Integer.class, tenant, workspace);
        int outboxBefore = tenantJdbc().queryForObject("select count(*) from integration.outbox_event where tenant_id=?::uuid and workspace_id=?::uuid and event_type='SALES_ORDER_CONFIRMED'", Integer.class, tenant, workspace);

        directOrder(sales, "direct-short-" + uuid(), directBody("IMMEDIATE", "1000000"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_SELLABLE_AVAILABILITY"));

        assertThat(tenantJdbc().queryForObject("select count(*) from sales.commercial_commitment where tenant_id=?::uuid and workspace_id=?::uuid and origin_type='DIRECT_ORDER'", Integer.class, tenant, workspace)).isEqualTo(commitmentsBefore);
        assertThat(tenantJdbc().queryForObject("select count(*) from sales.sales_order where tenant_id=?::uuid and workspace_id=?::uuid and order_source='DIRECT_ORDER'", Integer.class, tenant, workspace)).isEqualTo(ordersBefore);
        assertThat(tenantJdbc().queryForObject("select count(*) from warehouse.inventory_backing where tenant_id=?::uuid and workspace_id=?::uuid", Integer.class, tenant, workspace)).isEqualTo(backingBefore);
        assertThat(tenantJdbc().queryForObject("select count(*) from integration.outbox_event where tenant_id=?::uuid and workspace_id=?::uuid and event_type='SALES_ORDER_CONFIRMED'", Integer.class, tenant, workspace)).isEqualTo(outboxBefore);
    }

    @Test
    void purchaseRequestShortageRollsBackSubmittedStateCommitmentBackingAndCredit() throws Exception {
        ensureCommercialInventory();
        String buyer = accessToken(BUYER_EMAIL, "PORTAL");
        MvcResult created = mockMvc.perform(post("/api/v1/purchase-requests")
                        .header("Authorization", "Bearer " + buyer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentOption\":\"CREDIT_LINE\",\"requestedDeliveryDate\":\"2099-12-31\",\"deliveryProfileSnapshot\":\"Shortage rollback\",\"lines\":[{\"catalogItemId\":\"CAT-0002\",\"quantity\":1000000,\"unit\":\"UNIT\"}]}"))
                .andExpect(status().isCreated()).andReturn();
        String requestId = json(created).get("id").asText();
        UUID request = UUID.fromString(requestId);
        String etag = created.getResponse().getHeader("ETag");

        mockMvc.perform(post("/api/v1/purchase-requests/" + requestId + "/submissions")
                        .header("Authorization", "Bearer " + buyer)
                        .header("If-Match", etag)
                        .header("Idempotency-Key", "submit-shortage-" + uuid()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_SELLABLE_AVAILABILITY"));

        assertThat(tenantJdbc().queryForObject("select status from sales.purchase_request where id=?", String.class, request)).isEqualTo("DRAFT");
        assertThat(tenantJdbc().queryForObject("select count(*) from sales.commercial_commitment where purchase_request_id=?", Integer.class, request)).isZero();
        assertThat(tenantJdbc().queryForObject("select count(*) from warehouse.inventory_backing b join sales.commercial_commitment c on c.id=b.commercial_commitment_id where c.purchase_request_id=?", Integer.class, request)).isZero();
        assertThat(tenantJdbc().queryForObject("select count(*) from payments.credit_reservation where purchase_request_id=?", Integer.class, request)).isZero();
        assertThat(tenantJdbc().queryForObject("select count(*) from sales.idempotency_record where resource_id=? and operation='purchase-request-submission'", Integer.class, request)).isZero();
    }

    @Test
    void insufficientCreditRollsBackInventoryBackingAndCommercialRows() throws Exception {
        ensureCommercialInventory();
        String sales = accessToken(SALES_EMAIL, "PLATFORM");
        UUID tenant = UUID.fromString(tenantId());
        UUID workspace = UUID.fromString(workspaceId());
        UUID client = UUID.fromString(buyerClientAccountId());
        CreditAccountState original = tenantJdbc().query(
                "select credit_limit,credit_exposure,reserved_exposure,status from payments.credit_account where tenant_id=? and workspace_id=? and client_account_id=? and currency='PEN'",
                (rs, row) -> new CreditAccountState(rs.getBigDecimal(1), rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getString(4)), tenant, workspace, client)
                .stream().findFirst().orElse(null);
        BigDecimal originalClientLimit = tenantJdbc().queryForObject("select credit_limit from sales.client_account where tenant_id=? and workspace_id=? and id=?", BigDecimal.class, tenant, workspace, client);
        int commitmentsBefore = tenantJdbc().queryForObject("select count(*) from sales.commercial_commitment where tenant_id=? and workspace_id=? and origin_type='DIRECT_ORDER'", Integer.class, tenant, workspace);
        int ordersBefore = tenantJdbc().queryForObject("select count(*) from sales.sales_order where tenant_id=? and workspace_id=? and order_source='DIRECT_ORDER'", Integer.class, tenant, workspace);
        int backingBefore = tenantJdbc().queryForObject("select count(*) from warehouse.inventory_backing where tenant_id=? and workspace_id=?", Integer.class, tenant, workspace);
        int reservationsBefore = tenantJdbc().queryForObject("select count(*) from payments.credit_reservation where tenant_id=? and workspace_id=? and commercial_commitment_id is not null and status='RESERVED'", Integer.class, tenant, workspace);
        try {
            tenantJdbc().update("update sales.client_account set credit_limit=0,updated_at=current_timestamp where tenant_id=? and workspace_id=? and id=?", tenant, workspace, client);
            tenantJdbc().update("update payments.credit_account set credit_limit=0,credit_exposure=0,reserved_exposure=0,version=version+1,updated_at=current_timestamp where tenant_id=? and workspace_id=? and client_account_id=? and currency='PEN'",
                    tenant, workspace, client);

            directOrder(sales, "direct-credit-short-" + uuid(), directBody("CREDIT_LINE", "1"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("INSUFFICIENT_CREDIT"));

            assertThat(tenantJdbc().queryForObject("select count(*) from sales.commercial_commitment where tenant_id=? and workspace_id=? and origin_type='DIRECT_ORDER'", Integer.class, tenant, workspace)).isEqualTo(commitmentsBefore);
            assertThat(tenantJdbc().queryForObject("select count(*) from sales.sales_order where tenant_id=? and workspace_id=? and order_source='DIRECT_ORDER'", Integer.class, tenant, workspace)).isEqualTo(ordersBefore);
            assertThat(tenantJdbc().queryForObject("select count(*) from warehouse.inventory_backing where tenant_id=? and workspace_id=?", Integer.class, tenant, workspace)).isEqualTo(backingBefore);
            assertThat(tenantJdbc().queryForObject("select count(*) from payments.credit_reservation where tenant_id=? and workspace_id=? and commercial_commitment_id is not null and status='RESERVED'", Integer.class, tenant, workspace)).isEqualTo(reservationsBefore);
        } finally {
            tenantJdbc().update("update sales.client_account set credit_limit=?,updated_at=current_timestamp where tenant_id=? and workspace_id=? and id=?", originalClientLimit, tenant, workspace, client);
            if (original != null) {
                tenantJdbc().update("update payments.credit_account set credit_limit=?,credit_exposure=?,reserved_exposure=?,status=?,version=version+1,updated_at=current_timestamp where tenant_id=? and workspace_id=? and client_account_id=? and currency='PEN'",
                        original.limit(), original.exposure(), original.reserved(), original.status(), tenant, workspace, client);
            }
        }
    }

    private org.springframework.test.web.servlet.ResultActions directOrder(String token, String key, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/direct-orders")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private void ensureWarehouseGrant(String owner, UUID warehouseId, String memberId) throws Exception {
        var grants = json(mockMvc.perform(get("/api/v1/warehouses/" + warehouseId + "/access-grants")
                        .header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk()).andReturn());
        for (var grant : grants) {
            if (!memberId.equals(grant.path("membershipId").asText())) continue;
            if ("ACTIVE".equals(grant.path("status").asText())) return;
            mockMvc.perform(post("/api/v1/warehouses/" + warehouseId + "/access-grants")
                            .header("Authorization", "Bearer " + owner)
                            .header("If-Match", "\"" + grant.path("version").asLong() + "\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"membershipId\":\"" + memberId + "\"}"))
                    .andExpect(status().isOk());
            return;
        }
        mockMvc.perform(post("/api/v1/warehouses/" + warehouseId + "/access-grants")
                        .header("Authorization", "Bearer " + owner).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"membershipId\":\"" + memberId + "\"}"))
                .andExpect(status().isOk());
    }

    private void configureAllocatedLotTemperatureRange(UUID fulfillmentId, UUID lotId) throws Exception {
        UUID warehouseId = tenantJdbc().queryForObject("select l.warehouse_id from warehouse.physical_allocation_line l "
                        + "join logistics.fulfillment f on f.tenant_id=l.tenant_id and f.workspace_id=l.workspace_id "
                        + "and f.physical_allocation_id=l.physical_allocation_id where f.id=? and l.lot_id=?",
                UUID.class, fulfillmentId, lotId);
        UUID zoneId = tenantJdbc().queryForObject("select l.zone_id from warehouse.physical_allocation_line l "
                        + "join logistics.fulfillment f on f.tenant_id=l.tenant_id and f.workspace_id=l.workspace_id "
                        + "and f.physical_allocation_id=l.physical_allocation_id where f.id=? and l.lot_id=?",
                UUID.class, fulfillmentId, lotId);
        ensureWarehouseGrant(accessToken(OWNER_EMAIL, "PLATFORM"), warehouseId, membershipId(WAREHOUSE_EMAIL));
        String warehouse = accessToken(WAREHOUSE_EMAIL, "PLATFORM");
        var zones = json(mockMvc.perform(get("/api/v1/warehouses/" + warehouseId + "/zones")
                        .header("Authorization", "Bearer " + warehouse))
                .andExpect(status().isOk()).andReturn()).path("items");
        tools.jackson.databind.JsonNode allocatedZone = null;
        for (var candidate : zones) {
            if (zoneId.toString().equals(candidate.path("id").asText())) {
                allocatedZone = candidate;
                break;
            }
        }
        assertThat(allocatedZone).as("allocated lot storage zone is visible to its granted warehouse operator").isNotNull();
        mockMvc.perform(patch("/api/v1/warehouses/" + warehouseId + "/zones/" + zoneId)
                        .header("Authorization", "Bearer " + warehouse)
                        .header("If-Match", "\"" + allocatedZone.path("version").asLong() + "\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"temperatureMin\":2,\"temperatureMax\":8}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.temperatureMin").value(2))
                .andExpect(jsonPath("$.temperatureMax").value(8));
    }

    private String directBody(String paymentOption, String quantity) {
        return "{\"clientAccountId\":\"" + buyerClientAccountId() + "\",\"priority\":\"NORMAL\",\"requestedDeliveryDate\":\"2099-12-31\",\"deliveryProfileSnapshot\":\"Direct order delivery\",\"paymentOption\":\"" + paymentOption + "\",\"comment\":\"v0.14 direct order\",\"lines\":[{\"catalogItemId\":\"CAT-0002\",\"quantity\":" + quantity + ",\"unit\":\"UNIT\"}]}";
    }

    private record CreditAccountState(BigDecimal limit, BigDecimal exposure, BigDecimal reserved, String status) { }
}
