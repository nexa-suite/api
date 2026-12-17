package com.nexa.api.edge.presentation.internal;

import com.nexa.api.support.PostgresIntegrationSupport;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jdbc.InternalOperatorJdbcOperations;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static com.nexa.api.edge.security.InternalOperatorAuthenticationFilter.OPERATOR_ID_HEADER;
import static com.nexa.api.edge.security.InternalOperatorAuthenticationFilter.OPERATOR_TOKEN_HEADER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
class InternalServiceIncidentIT extends PostgresIntegrationSupport {
    private static final String PATH = "/api/v1/internal/console/service-incidents";
    private static final Operator OPENER = new Operator(UUID.randomUUID(), UUID.randomUUID().toString());
    private static final Operator RESOLVER = new Operator(UUID.randomUUID(), UUID.randomUUID().toString());

    @Autowired
    private InternalOperatorJdbcOperations operatorDatabase;

    @DynamicPropertySource
    static void operatorCredentials(DynamicPropertyRegistry registry) {
        registry.add("NEXA_INTERNAL_OPERATOR_ALLOWLIST", () -> OPENER.allowlistEntry() + "," + RESOLVER.allowlistEntry());
    }

    @Test
    void summarizesTechnicalProvisioningThroughTheIsolatedOperatorRole() throws Exception {
        String path = "/api/v1/internal/console/onboarding-summary";
        mockMvc.perform(get(path)).andExpect(status().isForbidden());
        JsonNode before = summary(path);
        UUID tenant = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        try {
            jdbc.update("""
                    insert into tenant_management.tenant(id,name,slug,status,created_at,updated_at)
                    values(?,?,?,'ACTIVE',current_timestamp,current_timestamp)
                    """, tenant, "Provisioning summary fixture", "summary-" + tenant);
            jdbc.update("""
                    insert into tenant_management.workspace(id,tenant_id,name,slug,status,created_at,updated_at)
                    values(?,?,?,?,'ACTIVE',current_timestamp,current_timestamp)
                    """, workspace, tenant, "Provisioning summary fixture", "summary-" + workspace);
            jdbc.update("""
                    insert into tenant_management.tenant_business_database_provisioning_task(task_id,tenant_id,workspace_id)
                    values(?,?,?)
                    """, UUID.randomUUID(), tenant, workspace);

            JsonNode pending = summary(path);
            assertThat(pending.path("total").asLong()).isEqualTo(before.path("total").asLong() + 1);
            assertThat(pending.path("pending").asLong()).isEqualTo(before.path("pending").asLong() + 1);

            jdbc.update("""
                    update tenant_management.tenant_business_database_provisioning_task
                    set status='READY', completed_at=current_timestamp where tenant_id=?
                    """, tenant);
            JsonNode unbound = summary(path);
            assertThat(unbound.path("total").asLong()).isEqualTo(pending.path("total").asLong());
            assertThat(unbound.path("pending").asLong()).isEqualTo(before.path("pending").asLong());
            assertThat(unbound.path("ready").asLong()).isEqualTo(before.path("ready").asLong());
            assertThat(unbound.path("attention").asLong()).isEqualTo(before.path("attention").asLong() + 1);
        } finally {
            jdbc.update("delete from tenant_management.tenant_business_database_provisioning_task where tenant_id=?", tenant);
            jdbc.update("delete from tenant_management.workspace where id=?", workspace);
            jdbc.update("delete from tenant_management.tenant where id=?", tenant);
        }
    }

    private JsonNode summary(String path) throws Exception {
        var result = mockMvc.perform(OPENER.request(get(path))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.observedAt").isNotEmpty())
                .andExpect(jsonPath("$.tenantId").doesNotExist())
                .andExpect(jsonPath("$.workspaceId").doesNotExist()).andReturn();
        return JsonMapper.shared().readTree(result.getResponse().getContentAsString());
    }

    @Test
    void aggregatesSeparateTenantBindingsAndOnlyRecentIncidentActivity() throws Exception {
        String path = "/api/v1/internal/console/operations-summary";
        mockMvc.perform(get(path)).andExpect(status().isForbidden());
        JsonNode before = summary(path);
        UUID readyTenant = UUID.randomUUID();
        UUID suspendedTenant = UUID.randomUUID();
        UUID recentIncident = UUID.randomUUID();
        UUID oldIncident = UUID.randomUUID();
        try {
            registerDatabaseBinding(readyTenant, "READY");
            registerDatabaseBinding(suspendedTenant, "SUSPENDED");
            jdbc.update("""
                    insert into tenant_management.internal_service_incident
                       (id,component,opened_by_operator_id,opened_at,resolved_by_operator_id,resolved_at)
                    values (?, 'API', ?, statement_timestamp() - interval '2 days',
                            ?, statement_timestamp() - interval '1 day'),
                           (?, 'API', ?, statement_timestamp() - interval '40 days',
                            ?, statement_timestamp() - interval '39 days')
                    """, recentIncident, OPENER.id(), RESOLVER.id(), oldIncident, OPENER.id(), RESOLVER.id());

            JsonNode after = summary(path);
            Instant observedAt = Instant.parse(after.path("observedAt").asText());
            Instant windowStart = Instant.parse(after.path("incidentWindowStart").asText());
            assertThat(Duration.between(windowStart, observedAt)).isEqualTo(Duration.ofDays(30));
            assertThat(after.propertyNames()).containsExactlyInAnyOrder(
                    "observedAt", "incidentWindowStart", "databases", "incidents");
            assertThat(after.path("databases").propertyNames()).containsExactlyInAnyOrder(
                    "total", "ready", "provisioning", "suspended", "failed");
            assertThat(after.path("incidents").propertyNames()).containsExactlyInAnyOrder(
                    "open", "openedInWindow", "resolvedInWindow");
            assertThat(after.at("/databases/total").asLong()).isEqualTo(before.at("/databases/total").asLong() + 2);
            assertThat(after.at("/databases/ready").asLong()).isEqualTo(before.at("/databases/ready").asLong() + 1);
            assertThat(after.at("/databases/suspended").asLong()).isEqualTo(before.at("/databases/suspended").asLong() + 1);
            assertThat(after.at("/incidents/open").asLong()).isEqualTo(before.at("/incidents/open").asLong());
            assertThat(after.at("/incidents/openedInWindow").asLong())
                    .isEqualTo(before.at("/incidents/openedInWindow").asLong() + 1);
            assertThat(after.at("/incidents/resolvedInWindow").asLong())
                    .isEqualTo(before.at("/incidents/resolvedInWindow").asLong() + 1);
        } finally {
            jdbc.update("delete from tenant_management.internal_service_incident where id in (?,?)", recentIncident, oldIncident);
            jdbc.update("delete from tenant_management.tenant_business_database_binding where tenant_id in (?,?)",
                    readyTenant, suspendedTenant);
            jdbc.update("delete from tenant_management.tenant where id in (?,?)", readyTenant, suspendedTenant);
        }
    }

    private void registerDatabaseBinding(UUID tenant, String lifecycle) {
        jdbc.update("""
                insert into tenant_management.tenant(id,name,slug,status,created_at,updated_at)
                values(?,?,?,'ACTIVE',current_timestamp,current_timestamp)
                """, tenant, "Operations metrics fixture", "operations-" + tenant);
        jdbc.update("""
                insert into tenant_management.tenant_business_database_binding
                    (tenant_id,database_identity,credential_secret_reference,lifecycle_state) values (?,?,?,?)
                """, tenant, UUID.randomUUID(), "operations-fixture:" + tenant, lifecycle);
    }

    @Test
    void authenticatesOperatorsAndRecordsOneImmutableResolution() throws Exception {
        UUID incidentId = UUID.randomUUID();
        mockMvc.perform(get(PATH)).andExpect(status().isForbidden());
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body(incidentId, "API")))
                .andExpect(status().isForbidden());
        mockMvc.perform(OPENER.request(post(PATH)).header("Origin", "https://different.example")
                .contentType(MediaType.APPLICATION_JSON).content(body(incidentId, "API")))
                .andExpect(status().isForbidden());
        mockMvc.perform(OPENER.request(post(PATH)).contentType(MediaType.APPLICATION_JSON)
                .content(body(incidentId, "tenant-order")))
                .andExpect(status().isBadRequest());

        open(OPENER, incidentId).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.id").value(incidentId.toString()))
                .andExpect(jsonPath("$.state").value("OPEN"))
                .andExpect(jsonPath("$.openedByOperatorId").value(OPENER.id().toString()))
                .andExpect(jsonPath("$.openedAt").isNotEmpty())
                .andExpect(jsonPath("$.tenantId").doesNotExist())
                .andExpect(jsonPath("$.workspaceId").doesNotExist());
        open(OPENER, incidentId).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("OPEN"));
        open(RESOLVER, incidentId).andExpect(status().isConflict());
        open(RESOLVER, UUID.randomUUID()).andExpect(status().isConflict());
        mockMvc.perform(RESOLVER.request(get(PATH))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(incidentId.toString()));

        assertThat(operatorDatabase.readOnly(db -> db.queryForObject("SELECT count(*) FROM tenant_management.internal_service_incident", Long.class))
                .longValue()).as("an operator connection without a transaction actor has no RLS visibility").isZero();
        try (var runtime = openRuntimeConnection(); var statement = runtime.createStatement()) {
            assertThatThrownBy(() -> statement.executeQuery("SELECT * FROM tenant_management.internal_service_incident"))
                    .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("permission denied");
        }

        String resolution = PATH + "/" + incidentId + "/resolution";
        mockMvc.perform(RESOLVER.request(post(PATH + "/" + UUID.randomUUID() + "/resolution")))
                .andExpect(status().isNotFound());
        String first = mockMvc.perform(RESOLVER.request(post(resolution)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("RESOLVED"))
                .andExpect(jsonPath("$.resolvedByOperatorId").value(RESOLVER.id().toString()))
                .andExpect(jsonPath("$.resolvedAt").isNotEmpty()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(OPENER.request(post(resolution))).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().json(first));
        assertThatThrownBy(() -> operatorDatabase.readWrite(db -> db.update("DELETE FROM tenant_management.internal_service_incident WHERE id = ?", incidentId)))
                .isInstanceOf(DataAccessException.class);

        UUID nextIncidentId = UUID.randomUUID();
        open(OPENER, nextIncidentId).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("OPEN"));
        mockMvc.perform(OPENER.request(get(PATH))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(nextIncidentId.toString()))
                .andExpect(jsonPath("$[1].id").value(incidentId.toString()));
        mockMvc.perform(OPENER.request(post(PATH + "/" + nextIncidentId + "/resolution"))).andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions open(Operator actor, UUID id) throws Exception {
        return mockMvc.perform(actor.request(post(PATH)).contentType(MediaType.APPLICATION_JSON).content(body(id, "API")));
    }

    private static String body(UUID incidentId, String component) {
        return "{\"id\":\"" + incidentId + "\",\"component\":\"" + component + "\"}";
    }

    private record Operator(UUID id, String token) {
        MockHttpServletRequestBuilder request(MockHttpServletRequestBuilder request) {
            return request.header(OPERATOR_ID_HEADER, id.toString()).header(OPERATOR_TOKEN_HEADER, token);
        }

        String allowlistEntry() {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
                return id + "=" + HexFormat.of().formatHex(digest);
            } catch (NoSuchAlgorithmException exception) {
                throw new IllegalStateException(exception);
            }
        }
    }
}
