package com.nexa.api.support;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
class SalesSupervisionIT extends NexaWorkflowIntegrationSupport {
    private static final String ROUTE = "/api/v1/workspace-sales-supervision";
    private static final String ORDERS = "/api/v1/sales-orders";
    private static final String REQUESTS = "/api/v1/purchase-requests";

    @Test
    void ownerManagesAuditedSupervisionAndPortfolioFailsClosed() throws Exception {
        var bom = createSyntheticWorkspaceIdentity(OWNER_EMAIL, "business_operations_manager", "Sales supervisor");
        var otherBom = createSyntheticWorkspaceIdentity(OWNER_EMAIL, "business_operations_manager", "Other supervisor");
        String seller = membershipId(SALES_EMAIL);
        String path = ROUTE + "/" + seller;
        String ownerToken = "Bearer " + accessToken(OWNER_EMAIL, "PLATFORM");
        String bomToken = "Bearer " + accessToken(bom.email(), "PLATFORM");
        String otherToken = "Bearer " + accessToken(otherBom.email(), "PLATFORM");
        UUID account = UUID.fromString(buyerClientAccountId());
        UUID previousSeller = tenantJdbc().queryForObject(
                "select sales_owner_membership_id from sales.client_account where id=?", UUID.class, account);
        String detail = "/api/v1/client-accounts/" + account;
        long auditBefore = auditCount(seller);
        tenantJdbc().update("update sales.client_account set sales_owner_membership_id=? where id=?",
                UUID.fromString(seller), account);
        try {
            var order = createConfirmedSalesOrder();
            String orderPath = ORDERS + "/" + order.id();
            mockMvc.perform(get(orderPath).header("Authorization", ownerToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.clientAccountId").value(account.toString()));
            var request = createApprovedPurchaseRequest();
            String requestPath = REQUESTS + "/" + request.id();
            String proposalPayload = """
                    {"reason":"New quantity requested","lines":[{"catalogItemId":"CAT-0002","quantity":2,"unit":"UNIT"}]}
                    """;
            var proposed = mockMvc.perform(post(requestPath + "/material-changes")
                    .header("Authorization", "Bearer " + request.salesToken())
                    .header("If-Match", request.etag()).header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType("application/json").content(proposalPayload))
                    .andExpect(status().isOk()).andReturn();
            String proposalId = json(proposed).get("id").asText();
            var buyerDraft = mockMvc.perform(post(REQUESTS)
                    .header("Authorization", "Bearer " + accessToken(BUYER_EMAIL, "PORTAL"))
                    .contentType("application/json").content("""
                            {"lines":[{"catalogItemId":"CAT-0002","quantity":1,"unit":"UNIT"}]}
                            """))
                    .andExpect(status().isCreated()).andReturn();
            String draftPath = REQUESTS + "/" + json(buyerDraft).get("id").asText();
            mockMvc.perform(get(requestPath).header("Authorization", ownerToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(request.id()));
            assertOrderHidden(orderPath, account, bomToken);
            assertRequestHidden(requestPath, bomToken);
            mockMvc.perform(get(detail).header("Authorization", bomToken)).andExpect(status().isNotFound());
            mockMvc.perform(get(detail + "/messages").header("Authorization", bomToken)).andExpect(status().isNotFound());
            mockMvc.perform(put(path).header("Authorization", bomToken).contentType("application/json")
                    .content(body(bom.membershipId()))).andExpect(status().isForbidden());
            mockMvc.perform(put(path).header("Authorization", ownerToken).contentType("application/json")
                    .content(body(UUID.randomUUID()))).andExpect(status().isNotFound());
            for (int attempt = 0; attempt < 2; attempt++) {
                mockMvc.perform(put(path).header("Authorization", ownerToken).contentType("application/json")
                        .content(body(bom.membershipId()))).andExpect(status().isNoContent());
            }
            assertThat(auditCount(seller)).isEqualTo(auditBefore + 1);
            assertRuntimeBindingVisibility(seller, tenantId(), workspaceId(), true);
            assertRuntimeBindingVisibility(seller, tenantId(), UUID.randomUUID().toString(), false);
            assertRuntimeBindingVisibility(seller, UUID.randomUUID().toString(), workspaceId(), false);
            mockMvc.perform(get(ROUTE).header("Authorization", bomToken)).andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].salesMembershipId").value(seller))
                    .andExpect(jsonPath("$[0].active").value(true));
            mockMvc.perform(get(detail).header("Authorization", bomToken)).andExpect(status().isOk());
            mockMvc.perform(get(detail + "/messages").header("Authorization", bomToken)).andExpect(status().isOk());
            mockMvc.perform(get(ORDERS).param("clientAccountId", account.toString()).header("Authorization", bomToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[?(@.id=='" + order.id() + "')]").isNotEmpty());
            mockMvc.perform(get(orderPath).header("Authorization", bomToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(order.id()));
            mockMvc.perform(get(orderPath + "/events").header("Authorization", bomToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$").isNotEmpty());
            mockMvc.perform(get(REQUESTS).param("status", "CHANGES_PROPOSED").header("Authorization", bomToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[?(@.id=='" + request.id() + "')]").isNotEmpty());
            mockMvc.perform(get(requestPath).header("Authorization", bomToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(request.id()));
            mockMvc.perform(get(requestPath + "/events").header("Authorization", bomToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$").isNotEmpty());
            mockMvc.perform(get(requestPath + "/material-changes/current").header("Authorization", bomToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(proposalId));
            mockMvc.perform(get(requestPath + "/material-changes").header("Authorization", bomToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(proposalId));
            mockMvc.perform(get(REQUESTS).param("status", "DRAFT").header("Authorization", bomToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
            assertRequestHidden(draftPath, bomToken);
            mockMvc.perform(post(requestPath + "/rejections").header("Authorization", bomToken)
                    .header("If-Match", proposed.getResponse().getHeader("ETag"))
                    .contentType("application/json").content("{\"reviewNote\":\"No authority\"}"))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post(orderPath + "/confirmations").header("Authorization", bomToken)
                    .header("If-Match", order.etag())).andExpect(status().isForbidden());
            assertOrderHidden(orderPath, account, otherToken);
            assertRequestHidden(requestPath, otherToken);
            mockMvc.perform(get("/api/v1/client-accounts").param("salesOwnerMembershipId", UUID.randomUUID().toString())
                    .header("Authorization", bomToken)).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
            mockMvc.perform(get(detail).header("Authorization", otherToken)).andExpect(status().isNotFound());

            jdbc.update("update tenant_management.workspace_membership set version=version+1 where id=?", UUID.fromString(seller));
            mockMvc.perform(get(ROUTE).header("Authorization", ownerToken)).andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].active").value(false));
            mockMvc.perform(get(detail).header("Authorization", bomToken)).andExpect(status().isNotFound());
            assertOrderHidden(orderPath, account, bomToken);
            assertRequestHidden(requestPath, bomToken);

            mockMvc.perform(put(path).header("Authorization", ownerToken).contentType("application/json")
                    .content(body(otherBom.membershipId()))).andExpect(status().isNoContent());
            mockMvc.perform(get(detail).header("Authorization", otherToken)).andExpect(status().isOk());
            mockMvc.perform(get(orderPath + "/events").header("Authorization", otherToken)).andExpect(status().isOk());
            mockMvc.perform(get(requestPath + "/material-changes").header("Authorization", otherToken))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(proposalId));
            mockMvc.perform(delete(path).header("Authorization", ownerToken)).andExpect(status().isNoContent());
            mockMvc.perform(get(detail).header("Authorization", otherToken)).andExpect(status().isNotFound());
            assertOrderHidden(orderPath, account, otherToken);
            assertRequestHidden(requestPath, otherToken);
            assertThat(auditCount(seller)).isEqualTo(auditBefore + 3);
        } finally {
            mockMvc.perform(delete(path).header("Authorization", ownerToken)).andExpect(status().isNoContent());
            tenantJdbc().update("update sales.client_account set sales_owner_membership_id=? where id=?", previousSeller, account);
            retireSyntheticWorkspaceIdentity(bom);
            retireSyntheticWorkspaceIdentity(otherBom);
        }
    }

    private void assertOrderHidden(String orderPath, UUID account, String token) throws Exception {
        mockMvc.perform(get(ORDERS).param("clientAccountId", account.toString()).header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mockMvc.perform(get(orderPath).header("Authorization", token)).andExpect(status().isNotFound());
        mockMvc.perform(get(orderPath + "/events").header("Authorization", token)).andExpect(status().isNotFound());
    }

    private void assertRequestHidden(String requestPath, String token) throws Exception {
        for (String suffix : java.util.List.of("", "/events", "/material-changes", "/material-changes/current")) {
            mockMvc.perform(get(requestPath + suffix).header("Authorization", token)).andExpect(status().isNotFound());
        }
    }

    private static void assertRuntimeBindingVisibility(String seller, String tenant, String workspace, boolean visible)
            throws Exception {
        try (var connection = openRuntimeConnection()) {
            connection.setAutoCommit(false);
            try (var setScope = connection.prepareStatement("""
                    select set_config('app.current_tenant_id', ?, true), set_config('app.current_workspace_id', ?, true)
                    """);
                    var lookup = connection.prepareStatement("""
                            select 1 from tenant_management.workspace_sales_supervision where sales_membership_id=?
                            """)) {
                setScope.setString(1, tenant);
                setScope.setString(2, workspace);
                setScope.execute();
                lookup.setObject(1, UUID.fromString(seller));
                try (var result = lookup.executeQuery()) {
                    assertThat(result.next()).isEqualTo(visible);
                }
            } finally {
                connection.rollback();
            }
        }
    }

    private long auditCount(String seller) {
        return jdbc.queryForObject("""
                select count(*) from iam.security_audit_event
                where event_type in ('sales_supervision.assigned','sales_supervision.revoked')
                  and metadata_json ->> 'salesMembershipId' = ?
                """, Long.class, seller);
    }

    private static String body(UUID bom) {
        return "{\"bomMembershipId\":\"" + bom + "\"}";
    }
}
