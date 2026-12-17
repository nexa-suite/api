package com.nexa.api.salescommitment.infrastructure;

import com.nexa.api.support.NexaWorkflowIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
class PurchaseRequestDraftCreditIT extends NexaWorkflowIntegrationSupport {
    @Test
    void reopeningTracksOverdueAndRecoveryWithoutChangingPricesOrDraftVersion() throws Exception {
        ensureBuyerCreditAccountConfigured();
        UUID tenant = UUID.fromString(tenantId());
        UUID workspace = UUID.fromString(workspaceId());
        UUID account = UUID.fromString(buyerClientAccountId());
        UUID sku = tenantJdbc().queryForObject("select id from catalog_management.sellable_sku "
                + "where tenant_id=? and workspace_id=? and legacy_catalog_item_id='CAT-0002'",
                UUID.class, tenant, workspace);
        String auth = "Bearer " + accessToken(BUYER_EMAIL, "PORTAL");
        String drafts = "/api/v1/buyer/purchase-request-drafts";
        MvcResult created = mockMvc.perform(post(drafts).header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clientAccountId\":\"" + account + "\",\"requestedDeliveryDate\":\"2099-12-31\"}"))
                .andExpect(status().isCreated()).andReturn();
        UUID id = UUID.fromString(json(created).get("id").asText());
        String path = drafts + "/" + id;
        MvcResult lines = mockMvc.perform(put(path + "/lines").header("Authorization", auth)
                        .header("If-Match", created.getResponse().getHeader("ETag"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lines\":[{\"skuId\":\"" + sku + "\",\"quantity\":1,\"unit\":\"UNIT\"}]}"))
                .andExpect(status().isOk()).andReturn();
        MvcResult saved = mockMvc.perform(put(path + "/preferences").header("Authorization", auth)
                        .header("If-Match", lines.getResponse().getHeader("ETag"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentPreference\":\"CREDIT_LINE\",\"requestedDeliveryDate\":\"2099-12-31\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.creditResult").value("AVAILABLE")).andReturn();
        String version = saved.getResponse().getHeader("ETag");
        UUID receivable = UUID.randomUUID();
        try {
            tenantJdbc().update("""
                    insert into payments.receivable
                    (id,tenant_id,workspace_id,client_account_id,subject_type,subject_id,receivable_number,currency,
                     amount,amount_paid,due_at,status,created_at,updated_at)
                    values (?,?,?,?,'SALES_ORDER',?,?,'PEN',10,9.99,current_timestamp - interval '2 days',
                            'PARTIALLY_PAID',current_timestamp - interval '3 days',current_timestamp)
                    """, receivable, tenant, workspace, account, UUID.randomUUID(), "AR-" + uuid().substring(0, 12));
            MvcResult blocked = mockMvc.perform(get(path).header("Authorization", auth))
                    .andExpect(status().isOk()).andExpect(header().string("ETag", version))
                    .andExpect(jsonPath("$.creditResult").value("UNAVAILABLE")).andReturn();
            assertThat(json(blocked).get("lines")).isEqualTo(json(saved).get("lines"));
            mockMvc.perform(get(path + "/review").header("Authorization", auth))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.commercialReviewComplete").value(false))
                    .andExpect(jsonPath("$.readyToSubmit").value(false));
            assertThat(tenantJdbc().queryForObject("select credit_result from sales.purchase_request_draft "
                    + "where tenant_id=? and workspace_id=? and id=?", String.class, tenant, workspace, id))
                    .isEqualTo("AVAILABLE");

            tenantJdbc().update("update payments.receivable set amount_paid=amount,status='PAID' where id=?", receivable);
            MvcResult restored = mockMvc.perform(get(path).header("Authorization", auth))
                    .andExpect(status().isOk()).andExpect(header().string("ETag", version))
                    .andExpect(jsonPath("$.creditResult").value("AVAILABLE")).andReturn();
            assertThat(json(restored).get("lines")).isEqualTo(json(saved).get("lines"));
            mockMvc.perform(get(path + "/review").header("Authorization", auth))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.commercialReviewComplete").value(true));
        } finally {
            tenantJdbc().update("delete from payments.receivable where id=?", receivable);
        }
    }
}
