package com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure;

import com.nexa.api.tenantaccessgovernance.iam.infrastructure.notification.JdbcSecurityNotificationOutboxAdapter;
import com.nexa.api.tenantaccessgovernance.iam.application.port.out.OpaqueSecurityTokenPort;
import com.nexa.api.support.PostgresIntegrationSupport;
import com.nexa.api.shared.context.RlsRequestScope;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.TenantConfigurationPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jdbc.JdbcInvitationPersistenceAdapter;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.InvitationExpirationJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

@SpringBootTest
@TestPropertySource(properties = "nexa.security.notification-outbox.poll-delay=PT1H")
@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
class TenantAdministrationIT extends PostgresIntegrationSupport {
    @Autowired
    private JdbcSecurityNotificationOutboxAdapter notificationOutbox;

    @Autowired
    private InvitationExpirationJob invitationExpirationJob;

    @Autowired
    private JdbcInvitationPersistenceAdapter invitationPersistence;

    @Autowired
    private TenantConfigurationPort tenantConfiguration;

    @Autowired
    private OpaqueSecurityTokenPort opaqueTokens;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void restoreOwnerFixtureRoles() {
        replaceOwnerRoles(UUID.fromString(membershipId(OWNER_EMAIL)), Set.of("company_owner", "tenant_admin"));
    }

    @Test
    void invitationPasswordMinimumAndNewCredentialsFitBcrypt() throws Exception {
        String token = accessToken(OWNER_EMAIL, "PLATFORM");
        String path = "/api/v1/settings/security";
        var initial = mockMvc.perform(get(path).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        var before = (tools.jackson.databind.node.ObjectNode) json(initial);
        before.remove("version");
        String etag = initial.getResponse().getHeader("ETag");
        var update = before.deepCopy().put("passwordMinLength", 73).putNull("requiredEmailDomain");
        mockMvc.perform(patch(path).header("Authorization", "Bearer " + token).header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON).content(update.toString())).andExpect(status().isBadRequest());
        update.put("passwordMinLength", 72);
        var saved = mockMvc.perform(patch(path).header("Authorization", "Bearer " + token).header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON).content(update.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.passwordMinLength").value(72)).andReturn();
        try {
            String email = "password-limit-" + uuid() + "@example.test";
            createInvitation(token, email, "New teammate", "password-limit-" + uuid());
            var acceptance = tools.jackson.databind.json.JsonMapper.shared().createObjectNode()
                    .put("token", invitationToken(email));
            for (String password : List.of("Aa2".repeat(23), "é".repeat(72))) {
                var invalid = mockMvc.perform(post("/api/v1/organization-invitation-acceptances")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(acceptance.put("password", password).toString())).andReturn();
                assertThat(invalid.getResponse().getStatus()).isEqualTo(404);
            }
            var accepted = mockMvc.perform(post("/api/v1/organization-invitation-acceptances")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(acceptance.put("password", "Aa2".repeat(24)).toString())).andReturn();
            assertThat(accepted.getResponse().getStatus()).isEqualTo(201);
        } finally {
            mockMvc.perform(patch(path).header("Authorization", "Bearer " + token)
                    .header("If-Match", saved.getResponse().getHeader("ETag"))
                    .contentType(MediaType.APPLICATION_JSON).content(before.toString())).andExpect(status().isOk());
        }
    }

    @Test
    void technicalTenantAdminManagesAccessWithoutBusinessAuthority() throws Exception {
        UUID membership = UUID.fromString(membershipId(OWNER_EMAIL));
        replaceOwnerRoles(membership, Set.of("tenant_admin"));
        try {
            String admin = "Bearer " + accessToken(OWNER_EMAIL, "PLATFORM");
            for (String endpoint : List.of("/session", "/workspace-memberships", "/roles", "/settings/security",
                    "/settings/tools/buyer-catalog")) {
                mockMvc.perform(get("/api/v1" + endpoint).header("Authorization", admin)).andExpect(status().isOk());
            }
            for (String endpoint : List.of("/organization", "/organization/current", "/settings/regional",
                    "/plan-usage", "/catalog-items", "/client-accounts", "/sales-orders",
                    "/notifications", "/audit-logs")) {
                mockMvc.perform(get("/api/v1" + endpoint).header("Authorization", admin)).andExpect(status().isForbidden());
            }
            var workspaceMembers = json(mockMvc.perform(get("/api/v1/workspace-memberships").header("Authorization", admin))
                    .andExpect(status().isOk()).andReturn());
            for (var item : workspaceMembers) {
                assertThat(item.path("membershipType").asText()).isNotEqualTo("BUYER");
            }
            mockMvc.perform(get("/api/v1/workspace-memberships/" + membershipId(BUYER_EMAIL))
                    .header("Authorization", admin)).andExpect(status().isNotFound());
            var self = mockMvc.perform(get("/api/v1/workspace-memberships/" + membership).header("Authorization", admin))
                    .andExpect(status().isOk()).andReturn();
            mockMvc.perform(patch("/api/v1/workspace-memberships/" + membership + "/roles")
                            .header("Authorization", admin).header("If-Match", self.getResponse().getHeader("ETag"))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"roles\":[\"TENANT_ADMIN\",\"SALES\"]}"))
                    .andExpect(status().isForbidden());
            mockMvc.perform(patch("/api/v1/organization").header("Authorization", admin).header("If-Match", "\"0\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"legalName\":\"Test\",\"displayName\":\"Test\",\"operationCategory\":\"B2B_COLD_CHAIN_DISTRIBUTOR\"}"))
                    .andExpect(status().isForbidden());

            replaceOwnerRoles(membership, Set.of("company_owner"));
            String companyOwner = "Bearer " + accessToken(OWNER_EMAIL, "PLATFORM");
            mockMvc.perform(get("/api/v1/organization").header("Authorization", companyOwner)).andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/settings/regional").header("Authorization", companyOwner)).andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/audit-logs").header("Authorization", companyOwner)).andExpect(status().isOk());
        } finally {
            replaceOwnerRoles(membership, Set.of("company_owner", "tenant_admin"));
        }
    }

    @Test
    void roleToolsRestrictOnlySelectedGrantsAndRequireWorkspaceVersion() throws Exception {
        String path = "/api/v1/settings/tools/roles";
        String admin = "Bearer " + accessToken(OWNER_EMAIL, "PLATFORM");
        String sales = "Bearer " + accessToken(SALES_EMAIL, "PLATFORM");
        String change = "{\"role\":\"SALES\",\"permission\":\"catalog.read\",\"enabled\":false}";
        var initial = mockMvc.perform(get(path).header("Authorization", admin)).andExpect(status().isOk())
                .andReturn();
        String tag = initial.getResponse().getHeader("ETag");
        mockMvc.perform(get(path).header("Authorization", sales)).andExpect(status().isForbidden());
        mockMvc.perform(patch(path).header("Authorization", sales).header("If-Match", tag)
                .contentType(MediaType.APPLICATION_JSON).content(change)).andExpect(status().isForbidden());
        mockMvc.perform(patch(path).header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                .content(change)).andExpect(status().isPreconditionRequired());
        mockMvc.perform(patch(path).header("Authorization", admin).header("If-Match", tag)
                .contentType(MediaType.APPLICATION_JSON).content(change.replace("catalog.read", "tenant.role.manage")))
                .andExpect(status().isForbidden());
        try {
            for (String permission : List.of("catalog.read", "order_export.read", "client.credit.configuration.manage",
                    "client.address.manage", "document.download", "payment.read")) {
                String body = change.replace("catalog.read", permission);
                var saved = mockMvc.perform(patch(path).header("Authorization", admin).header("If-Match", tag)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn();
                mockMvc.perform(patch(path).header("Authorization", admin).header("If-Match", tag)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isPreconditionFailed());
                tag = saved.getResponse().getHeader("ETag");
                mockMvc.perform(get("/api/v1/session").header("Authorization", sales))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.membership.permissions", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(permission))))
                        .andExpect(jsonPath("$.membership.permissions", org.hamcrest.Matchers.hasItem("sales.order.read")));
                mockMvc.perform(get("/api/v1/session").header("Authorization", admin))
                        .andExpect(jsonPath("$.membership.permissions", org.hamcrest.Matchers.hasItem(permission)));
                if (permission.equals("catalog.read")) {
                    mockMvc.perform(get("/api/v1/catalog-items").header("Authorization", sales)).andExpect(status().isForbidden());
                }
                var restored = mockMvc.perform(patch(path).header("Authorization", admin).header("If-Match", tag)
                        .contentType(MediaType.APPLICATION_JSON).content(body.replace("false", "true")))
                        .andExpect(status().isOk()).andReturn();
                tag = restored.getResponse().getHeader("ETag");
                mockMvc.perform(get("/api/v1/session").header("Authorization", sales))
                        .andExpect(jsonPath("$.membership.permissions", org.hamcrest.Matchers.hasItem(permission)));
            }
        } finally {
            jdbc.update("delete from tenant_management.workspace_tool_revision where tenant_id=? and workspace_id=?",
                    UUID.fromString(tenantId()), UUID.fromString(workspaceId()));
        }
    }

    @Test
    void everyConfigurableToolRoundTripsWithoutChangingSiblingTools() throws Exception {
        String path = "/api/v1/settings/tools/roles";
        String admin = "Bearer " + accessToken(OWNER_EMAIL, "PLATFORM");
        String warehouse = "Bearer " + accessToken(WAREHOUSE_EMAIL, "PLATFORM");
        var initial = mockMvc.perform(get(path).header("Authorization", admin)).andExpect(status().isOk()).andReturn();
        var options = json(initial).get("tools");
        var pairs = new java.util.HashSet<String>();
        String tag = initial.getResponse().getHeader("ETag");
        try {
            for (int i = 0; i < options.size(); i++) {
                var option = options.get(i);
                String role = option.get("role").asText();
                String permission = option.get("permission").asText();
                assertThat(pairs.add(role + "/" + permission)).isTrue();
                assertThat(role).isIn("COMPANY_OWNER", "BUSINESS_OPERATIONS_MANAGER", "SALES", "WAREHOUSE", "DISPATCH");
                assertThat(permission).doesNotStartWith("tenant.");
                var restricted = options.deepCopy();
                var change = (tools.jackson.databind.node.ObjectNode) restricted.get(i);
                change.put("enabled", false);
                var saved = mockMvc.perform(patch(path).header("Authorization", admin).header("If-Match", tag)
                        .contentType(MediaType.APPLICATION_JSON).content(change.toString())).andExpect(status().isOk()).andReturn();
                assertThat(json(saved).get("tools")).isEqualTo(restricted);
                if (role.equals("WAREHOUSE") || role.equals("COMPANY_OWNER")) {
                    String user = role.equals("WAREHOUSE") ? warehouse : admin;
                    // This fixture also assigns TENANT_ADMIN to the owner, with an independent preference grant.
                    boolean retainedByAdmin = role.equals("COMPANY_OWNER") && permission.equals("notification.manage_preferences");
                    var session = mockMvc.perform(get("/api/v1/session").header("Authorization", user))
                            .andExpect(status().isOk()).andReturn();
                    var permissions = new java.util.HashSet<String>();
                    json(session).get("membership").get("permissions").forEach(key -> permissions.add(key.asText()));
                    assertThat(permissions.contains(permission)).as("%s / %s", role, permission).isEqualTo(retainedByAdmin);
                }
                if (permission.equals("inventory.receive")) {
                    mockMvc.perform(post("/api/v1/inventory/inbound-receipts").header("Authorization", warehouse)
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
                }
                var restored = mockMvc.perform(patch(path).header("Authorization", admin)
                        .header("If-Match", saved.getResponse().getHeader("ETag"))
                        .contentType(MediaType.APPLICATION_JSON).content(option.toString())).andExpect(status().isOk()).andReturn();
                assertThat(json(restored).get("tools")).isEqualTo(options);
                tag = restored.getResponse().getHeader("ETag");
            }
            assertThat(pairs).contains("COMPANY_OWNER/sales.order.cancel", "BUSINESS_OPERATIONS_MANAGER/sales.order.cancel",
                    "SALES/sales.order.create_manual", "DISPATCH/document.read",
                    "WAREHOUSE/inventory.adjust", "WAREHOUSE/inventory.receive", "WAREHOUSE/inventory.waste",
                    "COMPANY_OWNER/catalog.promotion.manage", "BUSINESS_OPERATIONS_MANAGER/catalog.price.manage",
                    "BUSINESS_OPERATIONS_MANAGER/sales.order.supervised.read", "BUSINESS_OPERATIONS_MANAGER/payment.reconcile");
        } finally {
            jdbc.update("delete from tenant_management.workspace_tool_revision where tenant_id=? and workspace_id=?",
                    UUID.fromString(tenantId()), UUID.fromString(workspaceId()));
        }
    }

    @Test
    void buyerCatalogPublicationIsScopedAndAppliesToExistingBuyerSessions() throws Exception {
        String policy = "/api/v1/settings/tools/buyer-catalog";
        String admin = "Bearer " + accessToken(OWNER_EMAIL, "PLATFORM");
        String sales = "Bearer " + accessToken(SALES_EMAIL, "PLATFORM");
        String buyer = "Bearer " + accessToken(BUYER_EMAIL, "PORTAL");
        UUID firstTenant = UUID.fromString(tenantId());
        UUID secondTenant = UUID.randomUUID();
        UUID secondWorkspace = UUID.randomUUID();
        UUID secondMembership = UUID.randomUUID();
        String secondSlug = "catalog-policy-" + secondTenant.toString().substring(0, 8);
        UUID user = jdbc.queryForObject("select id from iam.user_account where normalized_email = ?", UUID.class, BUYER_EMAIL);
        jdbc.update("""
                insert into tenant_management.tenant (id,name,slug,status,created_at,updated_at)
                values (?, ?, ?, 'ACTIVE', current_timestamp, current_timestamp)
                """, secondTenant, "Catalog policy verification", secondSlug);
        jdbc.update("""
                insert into tenant_management.workspace (id,tenant_id,name,slug,status,created_at,updated_at)
                values (?, ?, ?, ?, 'ACTIVE', current_timestamp, current_timestamp)
                """, secondWorkspace, secondTenant, "Catalog policy verification", secondSlug);
        jdbc.update("""
                insert into tenant_management.workspace_membership
                (id,tenant_id,workspace_id,user_id,membership_type,status,created_at,updated_at,version)
                values (?,?,?,?,'BUYER','ACTIVE',current_timestamp,current_timestamp,0)
                """, secondMembership, secondTenant, secondWorkspace, user);
        jdbc.update("""
                insert into tenant_management.membership_role_definition
                (membership_id,tenant_id,workspace_id,role_id,assigned_at)
                select ?,?,?,r.id,current_timestamp from tenant_management.role_definition r
                where r.tenant_id is null and r.code='buyer' on conflict do nothing
                """, secondMembership, secondTenant, secondWorkspace);
        String otherBuyer = "Bearer " + accessTokenForWorkspace(BUYER_EMAIL, "PORTAL", secondSlug);
        String drafts = "/api/v1/buyer/purchase-request-drafts";
        MvcResult created = mockMvc.perform(post(drafts).header("Authorization", buyer)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"clientAccountId\":\"" + buyerClientAccountId() + "\",\"requestedDeliveryDate\":\"2099-12-31\"}"))
                .andExpect(status().isCreated()).andReturn();
        String draftId = json(created).path("id").asText();

        try {
            mockMvc.perform(get(policy).header("Authorization", admin))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true))
                    .andExpect(jsonPath("$.version").value(0));
            mockMvc.perform(get("/api/v1/catalog-items").header("Authorization", buyer)).andExpect(status().isOk());
            mockMvc.perform(patch(policy).header("Authorization", sales).header("If-Match", "\"0\"")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}")).andExpect(status().isForbidden());
            mockMvc.perform(patch(policy).header("Authorization", admin)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}")).andExpect(status().isPreconditionRequired());
            mockMvc.perform(patch(policy).header("Authorization", admin).header("If-Match", "\"0\"")
                    .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isBadRequest());
            mockMvc.perform(patch(policy).header("Authorization", admin).header("If-Match", "\"0\"")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false))
                    .andExpect(jsonPath("$.version").value(1));
            mockMvc.perform(patch(policy).header("Authorization", admin).header("If-Match", "\"0\"")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}")).andExpect(status().isPreconditionFailed());
            for (String path : List.of("/api/v1/catalog-items", "/api/v1/catalog-items/CAT-0001",
                    "/api/v1/catalog-items/filter-options?kind=brand", "/api/v1/buyer/favorites")) {
                mockMvc.perform(get(path).header("Authorization", buyer)).andExpect(status().isForbidden());
            }
            mockMvc.perform(get("/api/v1/session").header("Authorization", buyer))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.membership.permissions", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem("catalog.read"))))
                    .andExpect(jsonPath("$.membership.permissions", org.hamcrest.Matchers.hasItem("buyer.order.read")));
            mockMvc.perform(get("/api/v1/session").header("Authorization", otherBuyer))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.membership.permissions", org.hamcrest.Matchers.hasItem("catalog.read")));
            try (var runtime = openRuntimeConnection()) {
                runtime.setAutoCommit(false);
                try (var setScope = runtime.prepareStatement("select set_config('app.current_tenant_id', ?, true)");
                     var readPolicy = runtime.prepareStatement(
                             "select enabled from tenant_management.buyer_catalog_setting where tenant_id = ?")) {
                    readPolicy.setObject(1, firstTenant);
                    setScope.setString(1, secondTenant.toString());
                    setScope.execute();
                    try (var row = readPolicy.executeQuery()) {
                        assertThat(row.next()).isFalse();
                    }
                    setScope.setString(1, firstTenant.toString());
                    setScope.execute();
                    try (var row = readPolicy.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getBoolean("enabled")).isFalse();
                    }
                } finally {
                    runtime.rollback();
                }
            }
            mockMvc.perform(get(drafts).header("Authorization", buyer)).andExpect(status().isOk());
            mockMvc.perform(get(drafts + "/" + draftId).header("Authorization", buyer))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(draftId));
            mockMvc.perform(get("/api/v1/catalog-items").header("Authorization", sales)).andExpect(status().isOk());
            assertThat(jdbc.queryForObject("""
                    select count(*) from iam.security_audit_event
                    where event_type='BUYER_CATALOG_SETTING_CHANGED' and tenant_id=?
                    """, Integer.class, firstTenant)).isEqualTo(1);
            mockMvc.perform(patch(policy).header("Authorization", admin).header("If-Match", "\"1\"")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
            mockMvc.perform(get("/api/v1/catalog-items").header("Authorization", buyer)).andExpect(status().isOk());
        } finally {
            jdbc.update("delete from tenant_management.buyer_catalog_setting where tenant_id = ?", firstTenant);
            tenantJdbc().update("delete from sales.purchase_request_draft where id = ?", UUID.fromString(draftId));
        }
    }

    @Test
    void organizationSettingsAreTypedAuditedAndOptimisticallyConcurrent() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        MvcResult profile = mockMvc.perform(get("/api/v1/organization").header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk()).andReturn();
        String etag = profile.getResponse().getHeader("ETag");
        long initialVersion = Long.parseLong(etag.replace("\"", ""));
        assertThat(etag).isNotBlank();

        mockMvc.perform(patch("/api/v1/organization").header("Authorization", "Bearer " + owner)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"legalName\":\"ICISA Test\",\"displayName\":\"ICISA Administration\",\"businessIdentifier\":\"IT-ADMIN\",\"operationCategory\":\"B2B_COLD_CHAIN_DISTRIBUTOR\"}"))
                .andExpect(status().isPreconditionRequired());
        MvcResult updated = mockMvc.perform(patch("/api/v1/organization").header("Authorization", "Bearer " + owner).header("If-Match", etag)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"legalName\":\"ICISA Test\",\"displayName\":\"ICISA Administration\",\"businessIdentifier\":\"IT-ADMIN\",\"operationCategory\":\"B2B_COLD_CHAIN_DISTRIBUTOR\"}"))
                .andExpect(status().isOk()).andReturn();
        assertThat(Long.parseLong(updated.getResponse().getHeader("ETag").replace("\"", ""))).isEqualTo(initialVersion + 1);
        String organizationAudit = jdbc.queryForObject("select metadata_json::text from iam.security_audit_event where event_type='ORGANIZATION_UPDATED' order by occurred_at desc limit 1", String.class);
        assertThat(organizationAudit).contains("oldValues", "newValues", "ICISA Test", "ICISA Administration", "IT-ADMIN");
        mockMvc.perform(patch("/api/v1/organization").header("Authorization", "Bearer " + owner).header("If-Match", etag)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"legalName\":\"ICISA Test\",\"displayName\":\"Stale\",\"businessIdentifier\":\"IT-ADMIN\",\"operationCategory\":\"B2B_COLD_CHAIN_DISTRIBUTOR\"}"))
                .andExpect(status().isPreconditionFailed());

        mockMvc.perform(get("/api/v1/settings/regional").header("Authorization", "Bearer " + owner)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/settings/units").header("Authorization", "Bearer " + owner)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/settings/security").header("Authorization", "Bearer " + owner)).andExpect(status().isOk());
        tools.jackson.databind.JsonNode accessMatrix = json(mockMvc.perform(get("/api/v1/access-matrix")
                        .header("Authorization", "Bearer " + owner)).andExpect(status().isOk()).andReturn());
        tools.jackson.databind.JsonNode operationsManager = null;
        for (tools.jackson.databind.JsonNode entry : accessMatrix) {
            if ("BUSINESS_OPERATIONS_MANAGER".equals(entry.path("role").asText())) {
                operationsManager = entry;
                break;
            }
        }
        assertThat(operationsManager).isNotNull();
        assertThat(operationsManager.path("permissions").size()).isZero();
        assertThat(operationsManager.path("permissionKeys").toString())
                .contains("catalog.read", "client.credit.configuration.manage", "payment.reconcile");
        mockMvc.perform(get("/api/v1/plan-usage").header("Authorization", "Bearer " + owner)).andExpect(status().isOk());
        mockMvc.perform(patch("/api/v1/settings/regional").header("Authorization", "Bearer " + owner).header("If-Match", "\"0\"")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"timezone\":\"UTC\",\"language\":\"xx\",\"currency\":\"USD\",\"countryRegion\":\"PE\",\"dateTimePolicy\":\"LOCALE\",\"locale\":\"en-US\"}"))
                .andExpect(status().isBadRequest());

        String buyer = accessToken(BUYER_EMAIL, "PORTAL");
        mockMvc.perform(get("/api/v1/organization").header("Authorization", "Bearer " + buyer)).andExpect(status().isForbidden());
		String pureOwner = accessToken(OWNER_EMAIL, "PLATFORM");
        String securityEtag = mockMvc.perform(get("/api/v1/settings/security").header("Authorization", "Bearer " + owner)).andExpect(status().isOk()).andReturn().getResponse().getHeader("ETag");
		mockMvc.perform(patch("/api/v1/settings/security").header("Authorization", "Bearer " + pureOwner).header("If-Match", securityEtag)
				.contentType(MediaType.APPLICATION_JSON).content("{\"passwordMinLength\":12,\"sessionDurationMinutes\":480,\"invitationExpirationHours\":72,\"requiredEmailDomain\":null}"))
				.andExpect(status().isOk());
    }

    @Test
    void companyOwnerCanManageOrganizationAndWorkforce() throws Exception {
        String pureOwner = accessToken(OWNER_EMAIL, "PLATFORM");
        MvcResult profile = mockMvc.perform(get("/api/v1/organization").header("Authorization", "Bearer " + pureOwner))
                .andExpect(status().isOk()).andReturn();
        String profileEtag = profile.getResponse().getHeader("ETag");
        mockMvc.perform(patch("/api/v1/organization").header("Authorization", "Bearer " + pureOwner).header("If-Match", profileEtag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"legalName\":\"Pure Owner Legal\",\"displayName\":\"Pure Owner Trade\",\"businessIdentifier\":\"PO-001\",\"operationCategory\":\"B2B_COLD_CHAIN_DISTRIBUTOR\"}"))
                .andExpect(status().isOk());

        String revokedEmail = "pure-owner-revoked-" + uuid().substring(0, 8) + "@example.test";
        MvcResult invitation = createInvitation(pureOwner, revokedEmail, "Revoked operator", "pure-owner-invite-" + uuid());
        mockMvc.perform(post("/api/v1/organization-invitations/" + json(invitation).get("id").asText() + "/revocations")
                        .header("Authorization", "Bearer " + pureOwner)
                        .header("If-Match", invitation.getResponse().getHeader("ETag")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVOKED"));

        String workforceEmail = "pure-owner-workforce-" + uuid().substring(0, 8) + "@example.test";
        createInvitation(pureOwner, workforceEmail, "Workforce operator", "pure-owner-workforce-invite-" + uuid());
        assertThat(acceptInvitationStatus(invitationToken(workforceEmail), "Workforce operator")).isEqualTo(201);
        String workforceMembership = membershipId(workforceEmail);
        String workforceEtag = "\"" + jdbc.queryForObject("select version from tenant_management.workspace_membership where id=?", Long.class, UUID.fromString(workforceMembership)) + "\"";

        MvcResult reassigned = mockMvc.perform(patch("/api/v1/workspace-memberships/" + workforceMembership + "/roles")
                        .header("Authorization", "Bearer " + pureOwner).header("If-Match", workforceEtag)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"roles\":[\"WAREHOUSE\"]}"))
                .andExpect(status().isOk()).andReturn();
        MvcResult suspended = mockMvc.perform(post("/api/v1/workspace-memberships/" + workforceMembership + "/suspensions")
                        .header("Authorization", "Bearer " + pureOwner).header("If-Match", reassigned.getResponse().getHeader("ETag")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DISABLED")).andReturn();
        mockMvc.perform(post("/api/v1/workspace-memberships/" + workforceMembership + "/reactivations")
                        .header("Authorization", "Bearer " + pureOwner).header("If-Match", suspended.getResponse().getHeader("ETag")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));

        mockMvc.perform(get("/api/v1/settings/security").header("Authorization", "Bearer " + pureOwner))
                .andExpect(status().isOk());
    }

    @Test
    void tenantAllowsOnlyItsExistingV1WorkspaceAndProtectsFinalOwnerAndAdministrator() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String ownerMembership = jdbc.queryForObject("select m.id::text from tenant_management.workspace_membership m join iam.user_account u on u.id=m.user_id where u.normalized_email=? and m.workspace_id=?", String.class, OWNER_EMAIL, UUID.fromString(workspaceId()));
        UUID ownerMembershipId = UUID.fromString(ownerMembership);
        List<TenantAdminRoleAssignment> otherAdminAssignments = otherTenantAdminAssignments(
                UUID.fromString(tenantId()), ownerMembershipId);
        try {
            removeTenantAdminAssignments(otherAdminAssignments);
            assertThat(activeTenantAdminCount(UUID.fromString(tenantId()))).isEqualTo(1);

            String key = "workspace-extra-" + uuid();
            mockMvc.perform(post("/api/v1/workspaces").header("Authorization", "Bearer " + owner).header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Extra Workspace\",\"slug\":\"extra-" + uuid().substring(0, 8) + "\"}"))
                    .andExpect(status().isConflict());
            assertThat(jdbc.queryForObject("select count(*) from tenant_management.workspace where tenant_id=?", Integer.class, UUID.fromString(tenantId()))).isEqualTo(1);

            String ownerMembershipVersion = jdbc.queryForObject("select version::text from tenant_management.workspace_membership where id=?", String.class, ownerMembershipId);
            mockMvc.perform(patch("/api/v1/workspace-memberships/" + ownerMembership + "/roles").header("Authorization", "Bearer " + owner).header("If-Match", "\"" + ownerMembershipVersion + "\"")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"roles\":[\"COMPANY_OWNER\"]}"))
                    .andExpect(status().isConflict());
            mockMvc.perform(get("/api/v1/workspaces/" + UUID.randomUUID()).header("Authorization", "Bearer " + owner)).andExpect(status().isNotFound());
        } finally {
            try {
                restoreTenantAdminAssignments(otherAdminAssignments);
            } finally {
                replaceOwnerRoles(ownerMembershipId, Set.of("company_owner", "tenant_admin"));
            }
        }
    }

    @Test
    void companyOwnerInvitationCannotCreateASecondActiveOwner() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + owner)
                        .header("Idempotency-Key", "owner-invite-" + uuid()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"second-owner-" + uuid().substring(0, 8) + "@example.test\",\"displayName\":\"Second Owner\",\"roles\":[\"COMPANY_OWNER\"]}"))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("select count(*) from tenant_management.workspace_membership m join tenant_management.workspace w on w.id=m.workspace_id join tenant_management.membership_role_definition a on a.membership_id=m.id join tenant_management.role_definition r on r.id=a.role_id where w.tenant_id=? and m.status='ACTIVE' and r.code='company_owner'", Integer.class, UUID.fromString(tenantId()))).isEqualTo(1);
    }

    @Test
    void companyOwnerWithoutTenantAdminCannotAssignCompanyOwnerOrManageWorkspaceSettings() throws Exception {
        UUID membership = UUID.fromString(membershipId(OWNER_EMAIL));
        List<String> originalRoles = jdbc.query("select r.code from tenant_management.membership_role_definition a "
                        + "join tenant_management.role_definition r on r.id=a.role_id where a.membership_id=? order by r.code",
                (rs, row) -> rs.getString(1), membership);
        assertThat(originalRoles).contains("company_owner", "tenant_admin");
        try {
            replaceOwnerRoles(membership, Set.of("company_owner"));
            String companyOwner = accessToken(OWNER_EMAIL, "PLATFORM");
            mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + companyOwner)
                            .header("Idempotency-Key", "owner-sales-invite-" + uuid()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"owner-sales-" + uuid().substring(0, 8)
                                    + "@example.test\",\"displayName\":\"Sales teammate\",\"roles\":[\"SALES\"]}"))
                    .andExpect(status().isCreated());
            mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + companyOwner)
                            .header("Idempotency-Key", "owner-role-invite-" + uuid()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"reserved-owner-" + uuid().substring(0, 8)
                                    + "@example.test\",\"displayName\":\"Reserved Owner\",\"roles\":[\"COMPANY_OWNER\"]}"))
                    .andExpect(status().isForbidden());

            String workspace = workspaceId();
            MvcResult settings = mockMvc.perform(get("/api/v1/workspaces/" + workspace + "/settings")
                            .header("Authorization", "Bearer " + companyOwner))
                    .andExpect(status().isOk()).andReturn();
            mockMvc.perform(patch("/api/v1/workspaces/" + workspace + "/settings")
                            .header("Authorization", "Bearer " + companyOwner)
                            .header("If-Match", settings.getResponse().getHeader("ETag"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"defaultWorkspaceBehavior\":\"STANDARD\",\"warehousePreferenceStrategy\":\"MANUAL\"}"))
                    .andExpect(status().isForbidden());
        } finally {
            replaceOwnerRoles(membership, new java.util.LinkedHashSet<>(originalRoles));
        }
    }

    @Test
    void businessOperationsManagerInvitationCanBeAcceptedWithOnlyCoordinationPermissions() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String email = "business-operations-manager-" + uuid().substring(0, 8) + "@example.test";
        MvcResult created = mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + owner)
                        .header("Idempotency-Key", "business-operations-manager-" + uuid()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"displayName\":\"Business Operations Manager\",\"roles\":[\"BUSINESS_OPERATIONS_MANAGER\"]}"))
                .andExpect(status().isCreated()).andReturn();
        String invitationId = json(created).get("id").asText();
        assertThat(jdbc.queryForObject("select count(*) from tenant_management.organization_invitation_role where invitation_id=? and role=?",
                Integer.class, UUID.fromString(invitationId), "BUSINESS_OPERATIONS_MANAGER")).isEqualTo(1);

        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + invitationToken(email) + "\",\"password\":\"" + TEST_PASSWORD
                                + "\",\"displayName\":\"Business Operations Manager\"}"))
                .andExpect(status().isCreated());

        String invited = accessToken(email, "PLATFORM");
        MvcResult session = mockMvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + invited))
                .andExpect(status().isOk()).andReturn();
        var membership = json(session).get("membership");
        List<String> roles = new java.util.ArrayList<>();
        membership.get("roles").forEach(role -> roles.add(role.asText()));
        assertThat(roles).containsExactly("BUSINESS_OPERATIONS_MANAGER");

        List<String> permissions = new java.util.ArrayList<>();
        membership.get("permissions").forEach(permission -> permissions.add(permission.asText()));
        assertThat(permissions).contains("delivery.exception.read", "delivery.exception.coordinate")
                .doesNotContain("inventory.release", "dispatch.assign", "dispatch.temperature");
        assertThat(RlsRequestScope.current()).as("acceptance scope is restored after success").isNull();

        String rollbackEmail = "business-operations-manager-rollback-" + uuid().substring(0, 8) + "@example.test";
        mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + owner)
                        .header("Idempotency-Key", "business-operations-manager-rollback-" + uuid()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + rollbackEmail + "\",\"displayName\":\"Business Operations Manager Rollback\",\"roles\":[\"BUSINESS_OPERATIONS_MANAGER\"]}"))
                .andExpect(status().isCreated());
        String rollbackToken = invitationToken(rollbackEmail);
        RlsRequestScope.Scope originalScope = new RlsRequestScope.Scope(UUID.randomUUID(), UUID.randomUUID());
        RlsRequestScope.set(originalScope.tenantId(), originalScope.workspaceId());
        try {
            assertThatThrownBy(() -> new TransactionTemplate(transactionManager).execute(status -> {
                var snapshot = invitationPersistence.findForUpdateByTokenHash(opaqueTokens.sha256(rollbackToken));
                assertThat(snapshot).isPresent();
                assertThat(RlsRequestScope.current()).isNotNull();
                assertThat(RlsRequestScope.current().tenantId().toString()).isEqualTo(tenantId());
                assertThat(RlsRequestScope.current().workspaceId().toString()).isEqualTo(workspaceId());
                assertThat(invitationPersistence.findForUpdateByTokenHash(opaqueTokens.sha256(rollbackToken))).isPresent();
                TransactionTemplate newTransaction = new TransactionTemplate(transactionManager);
                newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                String tenantScope = newTransaction.execute(inner -> jdbc.queryForObject(
                        "select current_setting('app.current_tenant_id', true)", String.class));
                String workspaceScope = newTransaction.execute(inner -> jdbc.queryForObject(
                        "select current_setting('app.current_workspace_id', true)", String.class));
                assertThat(tenantScope).isEqualTo(tenantId());
                assertThat(workspaceScope).isEqualTo(workspaceId());
                assertThat(tenantConfiguration.findTenantSecuritySettings(tenantId())).isPresent();
                throw new IllegalStateException("rollback scoped acceptance lookup");
            })).isInstanceOf(IllegalStateException.class).hasMessage("rollback scoped acceptance lookup");
            assertThat(RlsRequestScope.current()).as("original scope is restored after rollback").isEqualTo(originalScope);
        } finally {
            RlsRequestScope.clear();
        }
    }

    @Test
    void invitationAcceptanceLookupInstallsScopeBeforeLockingUnderRuntimeRls() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String email = "runtime-rls-invitation-" + uuid().substring(0, 8) + "@example.test";
        createInvitation(owner, email, "Runtime RLS invitee", "runtime-rls-invitation-" + uuid());
        String tokenHash = opaqueTokens.sha256(invitationToken(email));

        var runtimeDataSource = new DriverManagerDataSource(runtimeJdbcUrl(), RUNTIME_USERNAME, RUNTIME_PASSWORD);
        var runtimeJdbc = new JdbcTemplate(runtimeDataSource);
        var runtimeTransactionManager = new DataSourceTransactionManager(runtimeDataSource);
        var runtimeInvitationPersistence = new JdbcInvitationPersistenceAdapter(runtimeJdbc, runtimeTransactionManager);

        RlsRequestScope.clear();
        RlsRequestScope.enableCrossScopeWorkspaceScan();
        try {
            assertThatThrownBy(() -> new TransactionTemplate(runtimeTransactionManager).execute(status -> {
                assertThat(runtimeJdbc.queryForObject("select current_user", String.class)).isEqualTo(RUNTIME_USERNAME);
                assertThat(runtimeJdbc.queryForObject(
                        "select rolbypassrls from pg_roles where rolname=current_user", Boolean.class)).isFalse();

                runtimeJdbc.queryForObject("select set_config('app.invitation_accept_token_hash', ?, true)",
                        String.class, tokenHash);
                assertThat(runtimeJdbc.queryForObject(
                        "select count(*) from tenant_management.organization_invitation where token_hash=? and status='PENDING'",
                        Integer.class, tokenHash)).isEqualTo(1);
                assertThat(runtimeJdbc.queryForObject(
                        "select count(*) from (select id from tenant_management.organization_invitation where token_hash=? and status='PENDING' for update) locked",
                        Integer.class, tokenHash)).isZero();

                var snapshot = runtimeInvitationPersistence.findForUpdateByTokenHash(tokenHash);
                assertThat(snapshot).isPresent();
                assertThat(snapshot.orElseThrow().invitation().tenantId().value().toString()).isEqualTo(tenantId());
                assertThat(snapshot.orElseThrow().invitation().workspaceId().value().toString()).isEqualTo(workspaceId());
                assertThat(runtimeJdbc.queryForObject(
                        "select current_setting('app.current_tenant_id', true)", String.class)).isEqualTo(tenantId());
                assertThat(runtimeJdbc.queryForObject(
                        "select current_setting('app.current_workspace_id', true)", String.class)).isEqualTo(workspaceId());
                assertThat(runtimeJdbc.queryForObject(
                        "select current_setting('app.cross_scope_workspace_scan', true)", String.class)).isEmpty();
                assertThat(RlsRequestScope.current()).isEqualTo(
                        new RlsRequestScope.Scope(UUID.fromString(tenantId()), UUID.fromString(workspaceId())));
                assertThat(RlsRequestScope.crossScopeWorkspaceScanEnabled()).isFalse();

                throw new IllegalStateException("rollback runtime RLS invitation scope test");
            })).isInstanceOf(IllegalStateException.class).hasMessage("rollback runtime RLS invitation scope test");

            assertThat(RlsRequestScope.current()).as("null request scope is restored after rollback").isNull();
            assertThat(RlsRequestScope.crossScopeWorkspaceScanEnabled())
                    .as("pre-existing cross-scope flag is restored after rollback").isTrue();
        } finally {
            RlsRequestScope.clear();
        }
        assertThat(RlsRequestScope.current()).isNull();
        assertThat(RlsRequestScope.crossScopeWorkspaceScanEnabled()).isFalse();
    }

    @Test
    void invitationsPersistOnlyHashesCoordinateOutboxAndRejectReplay() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String email = "invited-" + uuid().substring(0, 8) + "@example.test";
        String key = "invitation-" + uuid();
        String body = "{\"email\":\"" + email + "\",\"displayName\":\"Invited Operator\",\"roles\":[\"SALES\",\"WAREHOUSE\"]}";
        MvcResult created = mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + owner).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated()).andReturn();
        String invitationId = json(created).get("id").asText();
        assertThat(created.getResponse().getContentAsString()).doesNotContain("token");
        String encrypted = jdbc.queryForObject("select payload_ciphertext from iam.security_notification_outbox where notification_type='ORGANIZATION_INVITATION' and recipient=? order by created_at desc limit 1", String.class, email);
        String hash = jdbc.queryForObject("select token_hash from tenant_management.organization_invitation where id=?", String.class, UUID.fromString(invitationId));
        assertThat(hash).hasSize(64);
        assertThat(encrypted).isNotBlank().doesNotContain(email);
        String payload = notificationOutbox.decrypt(encrypted);
        String token = payload.substring(payload.indexOf("token=") + 6, payload.indexOf('\n', payload.indexOf("token=")));
        assertThat(token).isNotBlank();
        MvcResult repeated = mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + owner).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated()).andReturn();
        assertThat(json(repeated).get("id").asText()).isEqualTo(invitationId);
        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"wrong\",\"password\":\"integration-test-password\",\"displayName\":\"Wrong\"}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\",\"password\":\"integration-test-password\",\"displayName\":\"Invited Operator\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\",\"password\":\"integration-test-password\",\"displayName\":\"Invited Operator\"}"))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select count(*) from tenant_management.membership_role_definition a join tenant_management.role_definition r on r.id=a.role_id join tenant_management.workspace_membership m on m.id=a.membership_id join iam.user_account u on u.id=m.user_id where u.normalized_email=? and r.code='sales'", Integer.class, email)).isEqualTo(1);
    }

    @Test
    void invitationLifecycleRotatesRevokesAndSerializesConcurrentAcceptance() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String resendEmail = "resend-invited-" + uuid().substring(0, 8) + "@example.test";
        MvcResult resendCreated = createInvitation(owner, resendEmail, "Resend operator", "resend-" + uuid());
        String oldToken = invitationToken(resendEmail);
        MvcResult resent = mockMvc.perform(post("/api/v1/organization-invitations/" + json(resendCreated).get("id").asText() + "/resends")
                        .header("Authorization", "Bearer " + owner).header("If-Match", resendCreated.getResponse().getHeader("ETag")))
                .andExpect(status().isOk()).andReturn();
        String replacementToken = invitationToken(resendEmail);
        assertThat(replacementToken).isNotEqualTo(oldToken);
        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + oldToken + "\",\"password\":\"" + TEST_PASSWORD + "\",\"displayName\":\"Old token\"}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + replacementToken + "\",\"password\":\"" + TEST_PASSWORD + "\",\"displayName\":\"Resend operator\"}"))
                .andExpect(status().isCreated());
        assertThat(json(resent).get("status").asText()).isEqualTo("PENDING");

        String revokeEmail = "revoke-invited-" + uuid().substring(0, 8) + "@example.test";
        MvcResult revokeCreated = createInvitation(owner, revokeEmail, "Revoke operator", "revoke-" + uuid());
        String revokedToken = invitationToken(revokeEmail);
        mockMvc.perform(post("/api/v1/organization-invitations/" + json(revokeCreated).get("id").asText() + "/revocations")
                        .header("Authorization", "Bearer " + owner).header("If-Match", revokeCreated.getResponse().getHeader("ETag")))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + revokedToken + "\",\"password\":\"" + TEST_PASSWORD + "\",\"displayName\":\"Revoked operator\"}"))
                .andExpect(status().isNotFound());

        String concurrentEmail = "concurrent-invited-" + uuid().substring(0, 8) + "@example.test";
        MvcResult concurrentCreated = createInvitation(owner, concurrentEmail, "Concurrent operator", "concurrent-" + uuid());
        String concurrentToken = invitationToken(concurrentEmail);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
			List<Integer> statuses = executor.invokeAll(List.<Callable<Integer>>of(
                    () -> acceptInvitationStatus(concurrentToken, "Concurrent operator"),
                    () -> acceptInvitationStatus(concurrentToken, "Concurrent operator"))).stream().map(future -> {
                        try { return future.get(); } catch (Exception exception) { throw new RuntimeException(exception); }
                    }).toList();
            assertThat(statuses).contains(201).containsAnyOf(404, 409);
        } finally {
            executor.shutdownNow();
        }
        UUID concurrentInvitationId = UUID.fromString(json(concurrentCreated).get("id").asText());
        assertThat(jdbc.queryForObject("select status from tenant_management.organization_invitation where id=?", String.class, concurrentInvitationId)).isEqualTo("ACCEPTED");
        assertThat(jdbc.queryForObject("select count(*) from tenant_management.workspace_membership m join iam.user_account u on u.id=m.user_id where u.normalized_email=?", Integer.class, concurrentEmail)).isEqualTo(1);
    }

    @Test
    void membershipLifecycleUsesIfMatchAndRevalidatesTheExistingSession() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String email = "lifecycle-member-" + uuid().substring(0, 8) + "@example.test";
        MvcResult created = createInvitation(owner, email, "Lifecycle member", "lifecycle-" + uuid());
        String token = invitationToken(email);
        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\",\"password\":\"" + TEST_PASSWORD + "\",\"displayName\":\"Lifecycle member\"}"))
                .andExpect(status().isCreated());
        String memberToken = accessToken(email, "PLATFORM");
        String membershipId = membershipId(email);
        long authorizationVersionBeforeSuspension = jdbc.queryForObject(
                "select authorization_version from tenant_management.membership_authorization_state where membership_id=?",
                Long.class, UUID.fromString(membershipId));
        MvcResult detail = mockMvc.perform(get("/api/v1/workspace-memberships/" + membershipId).header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk()).andReturn();
        String version = detail.getResponse().getHeader("ETag");
        mockMvc.perform(post("/api/v1/workspace-memberships/" + membershipId + "/suspensions").header("Authorization", "Bearer " + owner).header("If-Match", version))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select authorization_version from tenant_management.membership_authorization_state where membership_id=?",
                Long.class, UUID.fromString(membershipId))).isEqualTo(authorizationVersionBeforeSuspension + 1);
        assertThat(jdbc.queryForObject("select count(*) from iam.refresh_session where membership_id=? and revoked_at is not null",
                Integer.class, UUID.fromString(membershipId))).isGreaterThanOrEqualTo(1);
        mockMvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + memberToken)).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/workspace-memberships/" + membershipId + "/suspensions").header("Authorization", "Bearer " + owner).header("If-Match", version))
                .andExpect(status().isPreconditionFailed());

        MvcResult suspended = mockMvc.perform(get("/api/v1/workspace-memberships/" + membershipId).header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk()).andReturn();
        MvcResult reactivated = mockMvc.perform(post("/api/v1/workspace-memberships/" + membershipId + "/reactivations").header("Authorization", "Bearer " + owner).header("If-Match", suspended.getResponse().getHeader("ETag")))
                .andExpect(status().isOk()).andReturn();
        mockMvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + memberToken)).andExpect(status().isUnauthorized());
        String replacementToken = accessToken(email, "PLATFORM");
        mockMvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + replacementToken)).andExpect(status().isOk());

        MvcResult revoked = mockMvc.perform(post("/api/v1/workspace-memberships/" + membershipId + "/revocations")
                        .header("Authorization", "Bearer " + owner)
                        .header("If-Match", reactivated.getResponse().getHeader("ETag")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVOKED")).andReturn();
        assertThat(jdbc.queryForObject("select count(*) from tenant_management.membership_admin_event where target_membership_id=? and event_type='MEMBERSHIP_REVOKED'",
                Integer.class, UUID.fromString(membershipId))).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from tenant_management.workspace_membership where id=?",
                String.class, UUID.fromString(membershipId))).isEqualTo("REVOKED");
        mockMvc.perform(get("/api/v1/session").header("Authorization", "Bearer " + replacementToken)).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/workspace-memberships/" + membershipId + "/reactivations")
                        .header("Authorization", "Bearer " + owner)
                        .header("If-Match", revoked.getResponse().getHeader("ETag")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MEMBERSHIP_REVOKED"));
    }

    @Test
    void workspaceSettingsHaveOneCanonicalWarehouseStrategyAndCustomFieldsHaveAFullLifecycle() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String workspace = workspaceId();
        MvcResult workspaceSettings = mockMvc.perform(get("/api/v1/workspaces/" + workspace + "/settings").header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk()).andReturn();
        MvcResult operational = mockMvc.perform(get("/api/v1/workspaces/" + workspace + "/operational-settings").header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk()).andReturn();
        assertThat(json(workspaceSettings).get("warehousePreferenceStrategy").asText())
                .isEqualTo(json(operational).get("defaultWarehouseSelectionPolicy").asText());
        assertThat(jdbc.queryForObject("select count(*) from information_schema.columns where table_schema='tenant_management' and table_name='workspace_settings' and column_name='warehouse_preference_strategy'", Integer.class)).isZero();

        String strategy = json(operational).get("defaultWarehouseSelectionPolicy").asText();
        String settingsBody = "{\"defaultWorkspaceBehavior\":\"STANDARD\",\"warehousePreferenceStrategy\":\"" + strategy + "\"}";
        mockMvc.perform(patch("/api/v1/workspaces/" + workspace + "/settings").header("Authorization", "Bearer " + owner)
                        .header("If-Match", workspaceSettings.getResponse().getHeader("ETag")).contentType(MediaType.APPLICATION_JSON).content(settingsBody))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select warehouse_preference_strategy from tenant_management.operational_settings where workspace_id=?", String.class, UUID.fromString(workspace))).isEqualTo(strategy);

        String fieldKey = "field" + uuid().replace("-", "").substring(0, 8);
        MvcResult field = mockMvc.perform(post("/api/v1/custom-field-definitions").header("Authorization", "Bearer " + owner).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fieldKey\":\"" + fieldKey + "\",\"label\":\"Customer segment\",\"fieldKind\":\"TEXT\",\"scope\":\"CLIENT_ACCOUNT\",\"required\":true,\"uniqueValue\":true,\"displayOrder\":10,\"active\":true}"))
                .andExpect(status().isCreated()).andReturn();
        String fieldId = json(field).get("id").asText();
        MvcResult edited = mockMvc.perform(patch("/api/v1/custom-field-definitions/" + fieldId).header("Authorization", "Bearer " + owner)
                        .header("If-Match", field.getResponse().getHeader("ETag")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fieldKey\":\"" + fieldKey + "\",\"label\":\"Customer segment updated\",\"fieldKind\":\"TEXT\",\"scope\":\"CLIENT_ACCOUNT\",\"required\":true,\"uniqueValue\":true,\"displayOrder\":20,\"active\":true}"))
                .andExpect(status().isOk()).andReturn();
        MvcResult deactivated = mockMvc.perform(post("/api/v1/custom-field-definitions/" + fieldId + "/deactivations").header("Authorization", "Bearer " + owner)
                        .header("If-Match", edited.getResponse().getHeader("ETag"))).andExpect(status().isOk()).andReturn();
        assertThat(mockMvc.perform(get("/api/v1/custom-field-definitions").header("Authorization", "Bearer " + owner)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).doesNotContain(fieldId);
        assertThat(mockMvc.perform(get("/api/v1/custom-field-definitions?includeInactive=true").header("Authorization", "Bearer " + owner)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).contains(fieldId);
        mockMvc.perform(post("/api/v1/custom-field-definitions/" + fieldId + "/activations").header("Authorization", "Bearer " + owner)
                        .header("If-Match", deactivated.getResponse().getHeader("ETag"))).andExpect(status().isOk());
    }

    @Test
    void existingUserInvitationAuthenticatesBeforeCreatingMembership() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String email = "existing-invited-" + uuid().substring(0, 8) + "@example.test";
        UUID userId = UUID.randomUUID();
        String username = "existing_invited_" + userId.toString().replace("-", "").substring(0, 12);
        String passwordHash = jdbc.queryForObject("select password_hash from iam.password_credential c join iam.user_account u on u.id=c.user_id where u.normalized_email=?", String.class, OWNER_EMAIL);
        jdbc.update("insert into iam.user_account (id,email,normalized_email,username,normalized_username,display_name,preferred_language,status,created_at,updated_at,version) values (?,?,?,?,?,?,?,'ACTIVE',current_timestamp,current_timestamp,0)",
                userId, email, email, username, username, "Existing invitee", "en");
        jdbc.update("insert into iam.password_credential (user_id,password_hash,algorithm,changed_at) values (?,?,'bcrypt',current_timestamp)", userId, passwordHash);

        String key = "existing-invitation-" + uuid();
        mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + owner).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email + "\",\"displayName\":\"Existing invitee\",\"roles\":[\"SALES\"]}"))
                .andExpect(status().isCreated());
        String encrypted = jdbc.queryForObject("select payload_ciphertext from iam.security_notification_outbox where notification_type='ORGANIZATION_INVITATION' and recipient=? order by created_at desc limit 1", String.class, email);
        String payload = notificationOutbox.decrypt(encrypted);
        String token = payload.substring(payload.indexOf("token=") + 6, payload.indexOf('\n', payload.indexOf("token=")));

        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\",\"password\":\"wrong-existing-password\",\"displayName\":\"Ignored\"}"))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select count(*) from tenant_management.workspace_membership where user_id=?", Integer.class, userId)).isZero();

        mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\",\"password\":\"" + TEST_PASSWORD + "\",\"displayName\":\"Ignored\"}"))
                .andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("select count(*) from tenant_management.workspace_membership where user_id=?", Integer.class, userId)).isEqualTo(1);
    }

    @Test
    void boundedInvitationJobExpiresPendingInvitations() throws Exception {
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String email = "expiring-invited-" + uuid().substring(0, 8) + "@example.test";
        MvcResult created = mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + owner)
                        .header("Idempotency-Key", "expiry-invitation-" + uuid()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"displayName\":\"Expiring operator\",\"roles\":[\"WAREHOUSE\"]}"))
                .andExpect(status().isCreated()).andReturn();
        String invitationId = json(created).get("id").asText();
        jdbc.update("update tenant_management.organization_invitation set expires_at=current_timestamp - interval '1 minute' where id=?", UUID.fromString(invitationId));
        invitationExpirationJob.expireBatch();
        assertThat(jdbc.queryForObject("select status from tenant_management.organization_invitation where id=?", String.class, UUID.fromString(invitationId))).isEqualTo("EXPIRED");
    }

    private int createWorkspaceStatus(String owner, String slug, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/workspaces").header("Authorization", "Bearer " + owner).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Race\",\"slug\":\"" + slug + "\"}")).andReturn().getResponse().getStatus();
    }

    private void replaceOwnerRoles(UUID membershipId, java.util.Set<String> roleCodes) {
        UUID tenant = UUID.fromString(tenantId());
        UUID workspace = UUID.fromString(workspaceId());
        jdbc.update("delete from tenant_management.membership_role_definition where membership_id=?", membershipId);
        for (String roleCode : roleCodes) {
            int inserted = jdbc.update("insert into tenant_management.membership_role_definition "
                            + "(membership_id,tenant_id,workspace_id,role_id,assigned_at) "
                            + "select ?,?,?,r.id,current_timestamp from tenant_management.role_definition r "
                            + "where r.tenant_id is null and r.code=?",
                    membershipId, tenant, workspace, roleCode.toLowerCase(java.util.Locale.ROOT));
            if (inserted != 1) {
                throw new IllegalStateException("Expected one canonical role definition for " + roleCode);
            }
        }
    }

    private List<TenantAdminRoleAssignment> otherTenantAdminAssignments(UUID tenantId, UUID ownerMembershipId) {
        return jdbc.query("select a.membership_id,a.tenant_id,a.workspace_id,a.role_id,a.assigned_by_membership_id,a.assigned_at "
                        + "from tenant_management.membership_role_definition a "
                        + "join tenant_management.workspace_membership m on m.id=a.membership_id "
                        + "join tenant_management.workspace w on w.id=m.workspace_id "
                        + "join tenant_management.role_definition r on r.id=a.role_id "
                        + "where w.tenant_id=? and m.status='ACTIVE' and r.code='tenant_admin' "
                        + "and r.status='ACTIVE' and m.id<>?",
                (rs, row) -> new TenantAdminRoleAssignment(rs.getObject("membership_id", UUID.class),
                        rs.getObject("tenant_id", UUID.class), rs.getObject("workspace_id", UUID.class),
                        rs.getObject("role_id", UUID.class), rs.getObject("assigned_by_membership_id", UUID.class),
                        rs.getTimestamp("assigned_at")), tenantId, ownerMembershipId);
    }

    private void removeTenantAdminAssignments(List<TenantAdminRoleAssignment> assignments) {
        for (TenantAdminRoleAssignment assignment : assignments) {
            jdbc.update("delete from tenant_management.membership_role_definition where membership_id=? and role_id=?",
                    assignment.membershipId(), assignment.roleId());
        }
    }

    private void restoreTenantAdminAssignments(List<TenantAdminRoleAssignment> assignments) {
        for (TenantAdminRoleAssignment assignment : assignments) {
            jdbc.update("insert into tenant_management.membership_role_definition "
                            + "(membership_id,tenant_id,workspace_id,role_id,assigned_by_membership_id,assigned_at) "
                            + "values (?,?,?,?,?,?) on conflict (membership_id,role_id) do nothing",
                    assignment.membershipId(), assignment.tenantId(), assignment.workspaceId(), assignment.roleId(),
                    assignment.assignedByMembershipId(), assignment.assignedAt());
        }
    }

    private int activeTenantAdminCount(UUID tenantId) {
        return jdbc.queryForObject("select count(distinct m.id) from tenant_management.workspace_membership m "
                        + "join tenant_management.workspace w on w.id=m.workspace_id "
                        + "join tenant_management.membership_role_definition a on a.membership_id=m.id "
                        + "join tenant_management.role_definition r on r.id=a.role_id "
                        + "where w.tenant_id=? and m.status='ACTIVE' and r.code='tenant_admin' and r.status='ACTIVE'",
                Integer.class, tenantId);
    }

    private record TenantAdminRoleAssignment(UUID membershipId, UUID tenantId, UUID workspaceId, UUID roleId,
                                            UUID assignedByMembershipId, java.sql.Timestamp assignedAt) { }

    private MvcResult createInvitation(String owner, String email, String displayName, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/organization-invitations").header("Authorization", "Bearer " + owner).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email + "\",\"displayName\":\"" + displayName + "\",\"roles\":[\"SALES\"]}"))
                .andExpect(status().isCreated()).andReturn();
    }

    private String invitationToken(String recipient) {
        String encrypted = jdbc.queryForObject("select payload_ciphertext from iam.security_notification_outbox where notification_type='ORGANIZATION_INVITATION' and recipient=? order by created_at desc limit 1", String.class, recipient);
        String payload = notificationOutbox.decrypt(encrypted);
        int start = payload.indexOf("token=") + 6;
        return payload.substring(start, payload.indexOf('\n', start));
    }

    private int acceptInvitationStatus(String token, String displayName) throws Exception {
        return mockMvc.perform(post("/api/v1/organization-invitation-acceptances").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\",\"password\":\"" + TEST_PASSWORD + "\",\"displayName\":\"" + displayName + "\"}"))
                .andReturn().getResponse().getStatus();
    }

    private tools.jackson.databind.JsonNode json(MvcResult result) throws Exception {
        return tools.jackson.databind.json.JsonMapper.shared().readTree(result.getResponse().getContentAsString());
    }

}
