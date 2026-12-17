package com.nexa.api.support;

import com.nexa.api.bootstrap.local.LocalIdentityIds;
import com.nexa.api.bootstrap.runtime.events.VerifiedSystemWorkflowAccessContextResolver;
import com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorageResolver;
import com.nexa.api.catalogcommercialpolicy.infrastructure.seed.CatalogPersistenceBootstrap;
import com.nexa.api.catalogcommercialpolicy.infrastructure.seed.CatalogSkuPersistenceBootstrap;
import com.nexa.api.shared.context.RlsRequestScope;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jdbc.JdbcOrganizationAdministrationAdapter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import com.nexa.api.tenantaccessgovernance.iam.application.port.out.PasswordHashPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Live loopback API with restricted central runtime, independent Tenant PostgreSQL and private S3 resources. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "server.address=127.0.0.1",
        "nexa.integration.storage-provider=s3",
        "nexa.scheduling.enabled=true",
        "nexa.business-traceability.worker-delay-ms=1000",
        "nexa.documents.worker-delay-ms=1000"
})
@Import(DisposableHttpTenantFixtureIT.StorageConfiguration.class)
@EnabledIfSystemProperty(named = "nexa.http-fixture.enabled", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class DisposableHttpTenantFixtureIT extends PostgresIntegrationSupport {
    private static final Path STATE = stateDirectory();
    private static final String CATALOG_MARKER_A = "Fixture Tenant A Catalog";
    private static final String CATALOG_MARKER_B = "Fixture Tenant B Catalog";
    private static final String DISPATCH_EMAIL = "dispatch@icisa-test.local";
    private static final String DRIVER_EMAIL = "driver@icisa-test.local";
    private static final String BOM_EMAIL = "supervisor@icisa-test.local";
    private static final String TECHNICAL_ADMIN_EMAIL = "technical-admin@icisa-test.local";
    private static DisposableTenantObjectStorage objects;
    private static org.testcontainers.containers.GenericContainer<?> smtp;
    private static synchronized org.testcontainers.containers.GenericContainer<?> smtp() {
        if (smtp == null) {
            smtp = new org.testcontainers.containers.GenericContainer<>("axllent/mailpit:v1.26.0")
                    .withLabel("com.nexa.disposable-http-smtp", "true").withExposedPorts(1025)
                    .withCreateContainerCmdModifier(command -> command.getHostConfig().withMemory(134217728L)
                            .withPortBindings(new com.github.dockerjava.api.model.PortBinding(
                                    com.github.dockerjava.api.model.Ports.Binding.bindIpAndPort("127.0.0.1", 0),
                                    new com.github.dockerjava.api.model.ExposedPort(1025))))
                    .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forListeningPort());
            smtp.start();
        }
        return smtp;
    }
    private final List<AutoCloseable> owned = new ArrayList<>();
    private final List<JdbcTemplate> tenantDatabases = new ArrayList<>();
    private final String password = UUID.randomUUID().toString() + "A9!";
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    @LocalServerPort private int port;
    @Autowired private PasswordHashPort encoder;
    @Autowired private CatalogPersistenceBootstrap catalog;
    @Autowired private CatalogSkuPersistenceBootstrap skus;
    @Autowired private javax.sql.DataSource applicationDataSource;
    @Autowired private VerifiedSystemWorkflowAccessContextResolver workflowActors;
    private UUID tenantA;
    private UUID workspaceA;
    private UUID tenantB;
    private UUID workspaceB;
    private final String secondSlug = "fixture-" + UUID.randomUUID().toString().substring(0, 8);
    private final boolean capacityActors = Boolean.getBoolean("nexa.fixture.capacity-actors");

    @DynamicPropertySource
    static void isolatedRuntime(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.username", () -> RUNTIME_USERNAME);
        registry.add("spring.datasource.password", () -> RUNTIME_PASSWORD);
        registry.add("spring.datasource.hikari.maximum-pool-size", () ->
                Integer.getInteger("nexa.fixture.central-pool-size", 8));
        registry.add("NEXA_DATABASE_RUNTIME_USERNAME", () -> RUNTIME_USERNAME);
        registry.add("NEXA_DATABASE_RUNTIME_PASSWORD", () -> RUNTIME_PASSWORD);
        registry.add("nexa.object-storage.root", () -> STATE.resolve("legacy-unused").toString());
        registry.add("nexa.clamav.mode", () -> "deterministic-local");
        registry.add("spring.mail.host", () -> smtp().getHost());
        registry.add("spring.mail.port", () -> smtp().getMappedPort(1025));
        registry.add("nexa.security.smtp.host", () -> smtp().getHost());
        registry.add("nexa.security.smtp.port", () -> smtp().getMappedPort(1025));
        registry.add("nexa.security.smtp.required", () -> "true");
    }

    @BeforeAll
    void provisionOwnedResources() throws Exception {
        // Administrative fixture SQL is deliberately separate from the API's restricted DataSource.
        jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        tenantA = UUID.fromString(tenantId());
        workspaceA = UUID.fromString(workspaceId());
        tenantB = UUID.randomUUID();
        workspaceB = UUID.randomUUID();
        jdbc.update("insert into tenant_management.tenant(id,name,slug,status,created_at,updated_at) values(?,?,?,'ACTIVE',current_timestamp,current_timestamp)",
                tenantB, "Disposable second Tenant", secondSlug);
        jdbc.update("insert into tenant_management.workspace(id,tenant_id,name,slug,status,created_at,updated_at) values(?,?,?,?,'ACTIVE',current_timestamp,current_timestamp)",
                workspaceB, tenantB, "Disposable second Workspace", secondSlug);
        UUID owner = jdbc.queryForObject("select id from iam.user_account where normalized_email=?", UUID.class, OWNER_EMAIL);
        // Workspace membership provisioning also installs the actor required by scheduled workflows.
        new JdbcOrganizationAdministrationAdapter(jdbc).createWorkspaceMembership(
                tenantB.toString(), workspaceB.toString(), owner, Set.of("company_owner"), Instant.now());
        RlsRequestScope.set(tenantB, workspaceB);
        try {
            workflowActors.resolve(tenantB, workspaceB);
        } finally {
            RlsRequestScope.clear();
        }
        jdbc.update("update iam.password_credential set password_hash=?,algorithm='BCRYPT'", encoder.encode(password));
        createWorkforceIdentity(DISPATCH_EMAIL, "Dispatch", "dispatch");
        createWorkforceIdentity(DRIVER_EMAIL, "Driver", "driver");
        createWorkforceIdentity(BOM_EMAIL, "Responsable comercial", "business_operations_manager");
        createWorkforceIdentity(TECHNICAL_ADMIN_EMAIL, "Administración técnica", "tenant_admin");
        if (capacityActors) provisionCapacityActors();
        for (var scope : List.of(new UUID[]{tenantA, workspaceA}, new UUID[]{tenantB, workspaceB})) {
            var database = new DisposableTenantDatabase(scope[0], scope[1]);
            owned.add(database);
            tenantDatabases.add(database.admin());
            owned.add(TenantBusinessIntegrationFixture.registerIsolatedDatabase(scope[0], database));
            provisionTenantBusinessDatabase(scope[0], scope[1]);
            catalog.importExactTenantWorkspace(database.admin(), scope[0], scope[1]);
            skus.reconcileExactTenantWorkspace(database.admin(), scope[0], scope[1]);
            objects.provision(scope[0], scope[1]);
        }
        var aCredentials = TenantBusinessIntegrationFixture.credentials(TenantBusinessIntegrationFixture.credentialReference(tenantA));
        var bCredentials = TenantBusinessIntegrationFixture.credentials(TenantBusinessIntegrationFixture.credentialReference(tenantB));
        assertThat(aCredentials.jdbcUrl()).isNotEqualTo(bCredentials.jdbcUrl());
        assertThat(aCredentials.password().equals(bCredentials.password())).as("Tenant logins must use different fixture secrets").isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> java.sql.DriverManager.getConnection(
                bCredentials.jdbcUrl(), aCredentials.username(), aCredentials.password())).isInstanceOf(java.sql.SQLException.class);
        try (var connection = applicationDataSource.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("select current_user,rolbypassrls from pg_roles where rolname=current_user")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).isEqualTo("nexa_runtime");
            assertThat(rows.getBoolean(2)).isFalse();
        }
    }

    @AfterAll
    void cleanupOwnedResources() throws Exception {
        java.util.Collections.reverse(owned);
        for (var resource : owned) resource.close();
        Files.deleteIfExists(STATE.resolve("fixture.properties"));
        Files.deleteIfExists(STATE.resolve("operators.json"));
        Files.deleteIfExists(STATE.resolve("stop"));
        if (smtp != null) smtp.close();
    }

    @Test
    void liveIdentityTenantCatalogAndStorageRemainIsolated() throws Exception {
        verifyDispatchRoleSeparation();
        assertThat(tenantDatabases.get(0).update("update catalog_management.product_family set name=? where tenant_id=? and workspace_id=? and family_code='FAM-CAT-0002'",
                CATALOG_MARKER_A, tenantA, workspaceA)).isEqualTo(1);
        assertThat(tenantDatabases.get(1).update("update catalog_management.product_family set name=? where tenant_id=? and workspace_id=? and family_code='FAM-CAT-0002'",
                CATALOG_MARKER_B, tenantB, workspaceB)).isEqualTo(1);
        assertThat(tenantDatabases.get(0).update("update catalog_management.product set name=? where tenant_id=? and workspace_id=? and catalog_item_id='CAT-0002'",
                CATALOG_MARKER_A, tenantA, workspaceA)).isEqualTo(1);
        assertThat(tenantDatabases.get(1).update("update catalog_management.product set name=? where tenant_id=? and workspace_id=? and catalog_item_id='CAT-0002'",
                CATALOG_MARKER_B, tenantB, workspaceB)).isEqualTo(1);
        var identity = send("POST", "/api/v1/authentication/identity-sign-in", null,
                "{\"identifier\":\"" + OWNER_EMAIL + "\",\"password\":\"" + password + "\",\"surface\":\"PLATFORM\"}");
        assertThat(identity.statusCode()).isEqualTo(200);
        assertThat(json(identity).path("outcome").asText()).isEqualTo("CONTEXT_SELECTION_REQUIRED");
        String tokenA = signIn(WORKSPACE_SLUG);
        String tokenB = signIn(secondSlug);
        assertThat(send("GET", "/actuator/health", null, null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/v1/me/access-contexts", tokenA, null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/v1/client-accounts?page=0&size=10", tokenA, null).statusCode()).isEqualTo(200);
        var offer = send("GET", "/api/v1/client-accounts/" + buyerClientAccountId() + "/catalog-offers/CAT-0002?quantity=1", tokenA, null);
        assertThat(offer.statusCode()).isEqualTo(200);
        assertThat(json(offer).path("unitPrice").path("amount").decimalValue()).isGreaterThan(java.math.BigDecimal.ZERO);
        assertThat(send("GET", "/api/v1/catalog/products?page=0&size=10", tokenA, null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/v1/catalog/products?page=0&size=10", tokenB, null).statusCode()).isEqualTo(200);
        var itemA = send("GET", "/api/v1/catalog-items/CAT-0002", tokenA, null);
        var itemB = send("GET", "/api/v1/catalog-items/CAT-0002", tokenB, null);
        assertThat(itemA.statusCode()).isEqualTo(200);
        assertThat(itemB.statusCode()).isEqualTo(200);
        assertThat(json(itemA).path("itemName").asText()).isEqualTo(CATALOG_MARKER_A);
        assertThat(json(itemB).path("itemName").asText()).isEqualTo(CATALOG_MARKER_B);
        var a = objects.bind(tenantA, workspaceA);
        var b = objects.bind(tenantB, workspaceB);
        String keyA = "documents/" + tenantA + "/" + workspaceA + "/" + UUID.randomUUID() + ".pdf";
        String keyB = "documents/" + tenantB + "/" + workspaceB + "/" + UUID.randomUUID() + ".pdf";
        a.put(keyA, "%PDF-1.7\nTenant A".getBytes(java.nio.charset.StandardCharsets.UTF_8), "application/pdf");
        b.put(keyB, "%PDF-1.7\nTenant B".getBytes(java.nio.charset.StandardCharsets.UTF_8), "application/pdf");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> objects.credentialTryingOtherBucket(tenantA, tenantB).open(keyB))
                .hasMessageContaining("HTTP 403");
        assertThat(send("GET", "/api/v1/business-documents?page=0&size=10", tokenA, null).statusCode()).isEqualTo(200);
        if (Boolean.getBoolean("nexa.fixture.staging")) verifyStagingIsolation(tokenA, tokenB);
        verifyDocumentHttpJourney(tokenA, tokenB);
        DispatchFixture dispatch = Boolean.getBoolean("nexa.fixture.dispatch") ? prepareDispatchedDelivery() : null;
        if (Boolean.getBoolean("nexa.fixture.staging")) verifyCommercialNotifications();
        publishPrivateConnectionDetails(dispatch);
        long hold = Long.getLong("nexa.fixture.maximum-seconds", 0L);
        if (hold < 0 || hold > 3600) throw new IllegalArgumentException("Fixture lifetime must be between 0 and 3600 seconds");
        Instant deadline = Instant.now().plusSeconds(hold);
        while (Instant.now().isBefore(deadline) && !Files.exists(STATE.resolve("stop"))) Thread.sleep(250);
    }

    private void verifyCommercialNotifications() {
        UUID sales = UUID.fromString(membershipId(SALES_EMAIL));
        UUID owner = UUID.fromString(membershipId(OWNER_EMAIL));
        UUID technicalAdmin = UUID.fromString(membershipId(TECHNICAL_ADMIN_EMAIL));
        for (String type : List.of("PURCHASE_REQUEST_SUBMITTED", "SALES_ORDER_CONFIRMED")) {
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() ->
                    assertThat(tenantDatabases.get(0).queryForList("""
                            select distinct item.recipient_membership_id
                            from notifications.inbox_item item
                            join integration.outbox_event event using (event_id, tenant_id, workspace_id)
                            where event.tenant_id=? and event.workspace_id=? and event.event_type=?
                            """, UUID.class, tenantA, workspaceA, type))
                            .as("Commercial recipients for %s", type)
                            .contains(sales, owner).doesNotContain(technicalAdmin));
        }
    }

    private void verifyStagingIsolation(String tokenA, String tokenB) throws Exception {
        JdbcTemplate databaseA = tenantDatabases.get(0);
        JdbcTemplate databaseB = tenantDatabases.get(1);
        String identityQuery = "select system_identifier::text from pg_control_system()";
        assertThat(List.of(jdbc.queryForObject(identityQuery, String.class),
                databaseA.queryForObject(identityQuery, String.class),
                databaseB.queryForObject(identityQuery, String.class)))
                .as("Central and Tenant PostgreSQL cluster identities").doesNotHaveDuplicates();

        // The same slug in both workspaces checks isolation without creating products or customers.
        String slug = "staging-isolation-" + UUID.randomUUID();
        UUID brandA = createStagingBrand(tokenA, slug, "Marca de staging A");
        UUID brandB = createStagingBrand(tokenB, slug, "Marca de staging B");
        assertThat(brandA).isNotEqualTo(brandB);
        String ownBrand = "select id from catalog_management.brand where slug=? and tenant_id=? and workspace_id=?";
        assertThat(databaseA.queryForList(ownBrand, UUID.class, slug, tenantA, workspaceA)).containsExactly(brandA);
        assertThat(databaseB.queryForList(ownBrand, UUID.class, slug, tenantB, workspaceB)).containsExactly(brandB);
        String allBrands = "select id from catalog_management.brand where slug=?";
        assertThat(databaseA.queryForList(allBrands, UUID.class, slug)).containsExactly(brandA);
        assertThat(databaseB.queryForList(allBrands, UUID.class, slug)).containsExactly(brandB);
        assertThat(jdbc.queryForList(allBrands, UUID.class, slug)).isEmpty();
    }

    private UUID createStagingBrand(String token, String slug, String name) throws Exception {
        String body = JsonMapper.shared().writeValueAsString(java.util.Map.of("slug", slug, "name", name));
        var response = send("POST", "/api/v1/catalog/brands", token, body, null, UUID.randomUUID().toString());
        assertThat(response.statusCode()).as("Staging brand creation").isEqualTo(201);
        return UUID.fromString(json(response).path("id").asText());
    }

    private void createWorkforceIdentity(String email, String name, String role) {
        createWorkforceIdentity(email, name, role + "-fixture", role, tenantA, workspaceA, encoder.encode(password));
    }

    private void provisionCapacityActors() {
        String hash = encoder.encode(password);
        for (int index = 0; index < 100; index++) {
            String username = "capacity-" + index;
            String role = switch (index % 5) {
                case 3 -> "business_operations_manager";
                case 4 -> "warehouse";
                default -> "sales";
            };
            boolean primaryTenant = index % 2 == 0;
            createWorkforceIdentity(username + "@example.test", "Capacity " + index, username, role,
                    primaryTenant ? tenantA : tenantB, primaryTenant ? workspaceA : workspaceB, hash);
        }
    }

    private void createWorkforceIdentity(String email, String name, String username, String role,
            UUID tenant, UUID workspace, String passwordHash) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into iam.user_account
                (id,email,normalized_email,username,normalized_username,display_name,preferred_language,
                 status,created_at,updated_at,version)
                values (?,?,?,?,?,?,'es','ACTIVE',current_timestamp,current_timestamp,0)
                """, id, email, email, username, username, name);
        jdbc.update("""
                insert into iam.password_credential (user_id,password_hash,algorithm,changed_at)
                values (?,?,'BCRYPT',current_timestamp)
                """, id, passwordHash);
        new JdbcOrganizationAdministrationAdapter(jdbc).createWorkspaceMembership(
                tenant.toString(), workspace.toString(), id, Set.of(role), Instant.now());
    }

    private void verifyDispatchRoleSeparation() throws Exception {
        String dispatchToken = signIn(DISPATCH_EMAIL, WORKSPACE_SLUG);
        String driverToken = signIn(DRIVER_EMAIL, WORKSPACE_SLUG);
        var dispatch = json(send("GET", "/api/v1/session", dispatchToken, null)).path("membership");
        var driver = json(send("GET", "/api/v1/session", driverToken, null)).path("membership");
        assertThat(dispatch.path("roles").toString()).isEqualTo("[\"DISPATCH\"]");
        assertThat(driver.path("roles").toString()).isEqualTo("[\"DRIVER\"]");
        assertThat(dispatch.path("permissions").toString()).contains("dispatch.assign").doesNotContain("dispatch.start_route");
        assertThat(driver.path("permissions").toString()).contains("dispatch.start_route").doesNotContain("dispatch.assign");
        assertThat(send("GET", "/api/v1/driver/deliveries", dispatchToken, null).statusCode()).isEqualTo(403);
        assertThat(send("GET", "/api/v1/driver/deliveries", driverToken, null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/v1/dispatch-assignees", driverToken, null).statusCode()).isEqualTo(403);
        var roster = json(dispatchGet("/api/v1/dispatch-assignees", dispatchToken));
        assertThat(roster.toString()).contains(DRIVER_EMAIL).doesNotContain(DISPATCH_EMAIL);
    }

    private void verifyDocumentHttpJourney(String tokenA, String tokenB) throws Exception {
        String warehouseCode = "HTTP-" + UUID.randomUUID().toString().substring(0, 8);
        var created = send("POST", "/api/v1/warehouses", signIn(WAREHOUSE_EMAIL, WORKSPACE_SLUG),
                "{\"code\":\"" + warehouseCode + "\",\"name\":\"Disposable HTTP warehouse\",\"address\":\"Lima\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String warehouse = json(created).path("id").asText();
        String ownerMembership = membershipId(OWNER_EMAIL);
        assertThat(send("POST", "/api/v1/warehouses/" + warehouse + "/access-grants", tokenA,
                "{\"membershipId\":\"" + ownerMembership + "\"}").statusCode()).isEqualTo(200);
        tokenA = signIn(WORKSPACE_SLUG);
        byte[] photo = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/g5sAAAAASUVORK5CYII=");
        String key = "http-evidence-" + UUID.randomUUID();
        var requested = sendIdempotent("POST", "/api/v1/business-document-evidence/requests", tokenA, key,
                "application/json", ("{\"subjectType\":\"WAREHOUSE\",\"subjectId\":\"" + warehouse
                        + "\",\"originalFilename\":\"photo.png\",\"declaredContentType\":\"image/png\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(requested.statusCode()).isEqualTo(201);
        String evidence = json(requested).path("id").asText();
        String boundary = "fixture" + UUID.randomUUID().toString().replace("-", "");
        var content = new java.io.ByteArrayOutputStream();
        content.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"photo.png\"\r\nContent-Type: image/png\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        content.write(photo);
        content.write(("\r\n--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var uploaded = sendIdempotent("PUT", "/api/v1/business-document-evidence/" + evidence + "/content", tokenA,
                key, "multipart/form-data; boundary=" + boundary, content.toByteArray());
        assertThat(uploaded.statusCode()).isEqualTo(200);
        assertThat(json(uploaded).path("lifecycleStatus").asText()).isEqualTo("AVAILABLE");
        var downloaded = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/business-document-evidence/" + evidence + "/downloads"))
                .header("Authorization", "Bearer " + tokenA).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(downloaded.statusCode()).isEqualTo(200);
        assertThat(downloaded.body()).containsExactly(photo);
        var foreign = send("GET", "/api/v1/business-document-evidence/" + evidence, tokenB, null);
        assertThat(foreign.statusCode()).isEqualTo(400);
        assertThat(json(foreign).path("code").asText()).isEqualTo("INVALID_REQUEST");
        assertThat(foreign.body()).doesNotContain("photo.png").doesNotContain("tenant-resource:");
        assertThat(tenantJdbcFor(tenantB).queryForObject("select count(*) from business_documents.evidence_object where id=?", Integer.class, UUID.fromString(evidence))).isZero();
        String salesToken = signIn(SALES_EMAIL, WORKSPACE_SLUG);
        var offer = send("GET", "/api/v1/client-accounts/" + buyerClientAccountId() + "/catalog-offers/CAT-0002?quantity=1", salesToken, null);
        assertThat(offer.statusCode()).isEqualTo(200);
        String price = json(offer).path("unitPrice").path("amount").asText();
        var purchase = sendIdempotent("POST", "/api/v1/purchase-requests/field-submissions", salesToken,
                "http-purchase-" + UUID.randomUUID(), "application/json",
                ("{\"clientAccountId\":\"" + buyerClientAccountId() + "\",\"paymentOption\":\"CASH_ON_DELIVERY\","
                        + "\"requestedDeliveryDate\":\"2099-12-31\",\"deliveryProfileSnapshot\":\"Disposable HTTP request\","
                        + "\"lines\":[{\"catalogItemId\":\"CAT-0002\",\"quantity\":1,\"unit\":\"UNIT\",\"expectedUnitPrice\":"
                        + price + ",\"expectedCurrency\":\"PEN\"}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(purchase.statusCode()).isEqualTo(201);
        String purchaseId = json(purchase).path("id").asText();
        var documentRequest = sendIdempotent("POST", "/api/v1/business-document-generation-requests", tokenA,
                "http-document-" + UUID.randomUUID(), "application/json",
                ("{\"subjectType\":\"PURCHASE_REQUEST\",\"subjectId\":\"" + purchaseId
                        + "\",\"documentType\":\"PURCHASE_REQUEST_SUMMARY\",\"format\":\"PDF\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(documentRequest.statusCode()).isEqualTo(202);
        String documentId = json(documentRequest).path("documentId").asText();
        Instant generatedDeadline = Instant.now().plusSeconds(30);
        String status;
        do {
            status = json(send("GET", "/api/v1/business-documents/" + documentId, tokenA, null)).path("status").asText();
            if ("GENERATED".equals(status) || "FAILED".equals(status)) break;
            Thread.sleep(250);
        } while (Instant.now().isBefore(generatedDeadline));
        assertThat(status).isEqualTo("GENERATED");
        assertThat(send("GET", "/api/v1/business-documents/" + documentId + "/downloads", tokenA, null).statusCode()).isEqualTo(200);
        assertThat(send("DELETE", "/api/v1/business-document-evidence/" + evidence, tokenA, null).statusCode()).isEqualTo(204);
    }

    private DispatchFixture prepareDispatchedDelivery() throws Exception {
        UUID warehouseId = LocalIdentityIds.forWarehouse(tenantA, "ICISA-COLD-01");
        String owner = signIn(WORKSPACE_SLUG);
        boolean separateRoles = Boolean.getBoolean("nexa.fixture.split-dispatch");
        String coordinatorEmail = separateRoles ? DISPATCH_EMAIL : LOGISTICS_EMAIL;
        String driverEmail = separateRoles ? DRIVER_EMAIL : LOGISTICS_EMAIL;
        String driverMembership = membershipId(driverEmail);
        grantDispatchWarehouse(warehouseId, owner, membershipId(WAREHOUSE_EMAIL));
        grantDispatchWarehouse(warehouseId, owner, membershipId(coordinatorEmail));
        String warehouse = signIn(WAREHOUSE_EMAIL, WORKSPACE_SLUG);
        String sales = signIn(SALES_EMAIL, WORKSPACE_SLUG);
        String coordinator = signIn(coordinatorEmail, WORKSPACE_SLUG);
        String key = "dispatch-fixture-" + UUID.randomUUID();

        var order = dispatchPost("/api/v1/direct-orders", sales, null, key + "-order", 201, """
                {"clientAccountId":"%s","priority":"NORMAL","requestedDeliveryDate":"2099-12-31",
                 "deliveryProfileSnapshot":"Disposable HTTP delivery","paymentOption":"IMMEDIATE",
                 "lines":[{"catalogItemId":"CAT-0002","quantity":1,"unit":"UNIT"}]}
                """.formatted(buyerClientAccountId()));
        String orderId = json(order).path("id").asText();
        var fulfillment = dispatchPost("/api/v1/sales-orders/" + orderId + "/fulfillments",
                warehouse, etag(order), key + "-allocate", 201, null);
        String fulfillmentId = json(fulfillment).path("id").asText();
        var fulfillmentLines = json(fulfillment).path("lines");
        assertThat(fulfillmentLines.size()).isEqualTo(1);
        String fulfillmentLine = fulfillmentLines.get(0).path("id").asText();
        String path = "/api/v1/fulfillments/" + fulfillmentId;
        var picking = dispatchPost(path + "/picking-starts", warehouse, etag(fulfillment), key + "-picking", 200, null);
        var allocation = json(dispatchGet(path + "/physical-allocation", warehouse));
        var allocationLines = allocation.path("lines");
        assertThat(allocationLines.size()).isEqualTo(1);
        var line = allocationLines.get(0);
        var picked = dispatchPost(path + "/picking-confirmations", warehouse, etag(picking), key + "-pick", 200, """
                {"allocationVersion":%d,"lines":[{"fulfillmentLineId":"%s","skuId":"%s",
                 "quantity":1,"unit":"UNIT","physicalAllocationLineId":"%s","lotId":"%s","warehouseId":"%s"}]}
                """.formatted(allocation.path("version").asLong(), fulfillmentLine, line.path("skuId").asText(),
                line.path("physicalAllocationLineId").asText(), line.path("lotId").asText(), line.path("warehouseId").asText()));
        var packed = dispatchPost(path + "/packing", warehouse, etag(picked), key + "-pack", 200, null);
        var staged = dispatchPost(path + "/staging", warehouse, etag(packed), key + "-stage", 200, null);
        var ready = dispatchPost(path + "/ready-for-dispatch", warehouse, etag(staged), key + "-ready", 200, null);
        allocation = json(dispatchGet(path + "/physical-allocation", warehouse));
        String allocationId = allocation.path("allocationId").asText();
        long allocationVersion = allocation.path("version").asLong();
        var assignment = dispatchPost(path + "/driver-assignments", coordinator, etag(ready), key + "-assign", 200, """
                {"responsibleMembershipId":"%s","physicalAllocationId":"%s","physicalAllocationVersion":%d}
                """.formatted(driverMembership, allocationId, allocationVersion));
        line = allocation.path("lines").get(0);
        var outgoing = dispatchPost(path + "/outgoing-checks", warehouse, etag(assignment), key + "-check", 201, """
                {"physicalAllocationId":"%s","physicalAllocationVersion":%d,"observations":[
                 {"physicalAllocationLineId":"%s","observedLotId":"%s","observedQuantity":1}]}
                """.formatted(allocationId, allocationVersion, line.path("physicalAllocationLineId").asText(),
                line.path("lotId").asText()));
        var dispatched = dispatchPost(path + "/dispatches", coordinator, etag(assignment), key + "-dispatch", 200, """
                {"physicalAllocationId":"%s","physicalAllocationVersion":%d,"driverAssignmentId":"%s",
                 "driverAssignmentVersion":%d,"outgoingGoodsCheckId":"%s"}
                """.formatted(allocationId, allocationVersion, json(assignment).path("id").asText(),
                json(assignment).path("fulfillmentVersion").asLong(), json(outgoing).path("id").asText()));
        String deliveryId = json(dispatched).path("deliveryId").asText();
        var delivery = dispatchGet("/api/v1/deliveries/" + deliveryId, coordinator);
        assertThat(json(delivery).path("status").asText()).isEqualTo("DISPATCHED");
        etag(delivery);
        var readiness = json(dispatchGet("/api/v1/dispatch-readiness/" + fulfillmentId, coordinator));
        assertThat(readiness.path("deliveryId").asText()).isEqualTo(deliveryId);
        assertThat(readiness.path("deliveryStatus").asText()).isEqualTo("DISPATCHED");
        if (separateRoles) {
            String driver = signIn(driverEmail, WORKSPACE_SLUG);
            var assigned = dispatchGet("/api/v1/driver/deliveries/" + deliveryId, driver);
            assertThat(json(assigned).path("id").asText()).isEqualTo(deliveryId);
        }
        return new DispatchFixture(UUID.fromString(fulfillmentId), UUID.fromString(deliveryId));
    }

    private void grantDispatchWarehouse(UUID warehouseId, String owner, String membership) throws Exception {
        String path = "/api/v1/warehouses/" + warehouseId + "/access-grants";
        for (var grant : json(dispatchGet(path, owner))) {
            if (membership.equals(grant.path("membershipId").asText()) && "ACTIVE".equals(grant.path("status").asText())) return;
        }
        dispatchPost(path, owner, null, null, 200, "{\"membershipId\":\"" + membership + "\"}");
    }

    private HttpResponse<String> dispatchGet(String path, String token) throws Exception {
        var response = send("GET", path, token, null);
        assertThat(response.statusCode()).as("GET %s", path).isEqualTo(200);
        return response;
    }

    private HttpResponse<String> dispatchPost(String path, String token, String etag, String key, int status, String body) throws Exception {
        var response = send("POST", path, token, body, etag, key);
        assertThat(response.statusCode()).as("POST %s", path).isEqualTo(status);
        return response;
    }

    private static String etag(HttpResponse<String> response) {
        return response.headers().firstValue("ETag").orElseThrow(() -> new AssertionError("Expected fixture ETag"));
    }

    private record DispatchFixture(UUID fulfillmentId, UUID deliveryId) { }

    private HttpResponse<String> sendIdempotent(String method, String path, String token, String key, String contentType, byte[] body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).header("Content-Type", contentType)
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private String signIn(String slug) throws Exception { return signIn(OWNER_EMAIL, slug); }
    private String signIn(String email, String slug) throws Exception {
        var result = send("POST", "/api/v1/authentication/sign-in", null, "{\"identifier\":\"" + email
                + "\",\"password\":\"" + password + "\",\"workspaceSlug\":\"" + slug + "\",\"surface\":\"PLATFORM\"}");
        assertThat(result.statusCode()).isEqualTo(200);
        return json(result).path("accessToken").asText();
    }
    private HttpResponse<String> send(String method, String path, String token, String body) throws Exception {
        return send(method, path, token, body, null, null);
    }
    private HttpResponse<String> send(String method, String path, String token, String body, String etag, String key) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(30))
                .header("X-Nexa-Client", "NATIVE").header("X-Nexa-Surface", "PLATFORM").header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (etag != null) request.header("If-Match", etag);
        if (key != null) request.header("Idempotency-Key", key);
        return http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    private static JsonNode json(HttpResponse<String> response) { return JsonMapper.shared().readTree(response.body()); }
    private void publishPrivateConnectionDetails(DispatchFixture dispatch) throws Exception {
        Properties values = new Properties();
        values.setProperty("api-base-url", "http://127.0.0.1:" + port);
        values.setProperty("android-emulator-api-base-url", "http://10.0.2.2:" + port);
        values.setProperty("owner-email", OWNER_EMAIL);
        values.setProperty("owner-password", password);
        values.setProperty("buyer-email", BUYER_EMAIL);
        values.setProperty("sales-email", SALES_EMAIL);
        values.setProperty("sales-membership-id", membershipId(SALES_EMAIL));
        values.setProperty("buyer-client-account-id", buyerClientAccountId());
        values.setProperty("warehouse-email", WAREHOUSE_EMAIL);
        values.setProperty("logistics-email", LOGISTICS_EMAIL);
        values.setProperty("dispatch-email", DISPATCH_EMAIL);
        values.setProperty("driver-email", DRIVER_EMAIL);
        values.setProperty("bom-email", BOM_EMAIL);
        values.setProperty("technical-admin-email", TECHNICAL_ADMIN_EMAIL);
        values.setProperty("fixture-password", password);
        values.setProperty("workspace-slug-a", WORKSPACE_SLUG);
        values.setProperty("workspace-slug-b", secondSlug);
        values.setProperty("tenant-a-id", tenantA.toString());
        values.setProperty("tenant-b-id", tenantB.toString());
        values.setProperty("catalog-marker-a", CATALOG_MARKER_A);
        values.setProperty("catalog-marker-b", CATALOG_MARKER_B);
        if (capacityActors) values.setProperty("capacity-actor-count", "100");
        if (dispatch != null) {
            values.setProperty("dispatch-fulfillment-id", dispatch.fulfillmentId().toString());
            values.setProperty("dispatch-delivery-id", dispatch.deliveryId().toString());
            values.setProperty("dispatch-driver-email",
                    Boolean.getBoolean("nexa.fixture.split-dispatch") ? DRIVER_EMAIL : LOGISTICS_EMAIL);
        }
        Path file = STATE.resolve(".fixture.properties.pending");
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try (var writer = Files.newBufferedWriter(file)) { values.store(writer, "Disposable local fixture; do not commit or share"); }
        Files.move(file, STATE.resolve("fixture.properties"), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }
    private static Path stateDirectory() {
        try {
            String configured = System.getProperty("nexa.fixture.state-directory");
            Path result = configured == null ? Files.createTempDirectory("nexa-http-fixture-") : Path.of(configured);
            if (Files.isSymbolicLink(result) || !Files.isDirectory(result)) throw new IllegalStateException("Existing private fixture directory required");
            result = result.toRealPath();
            Files.setPosixFilePermissions(result, PosixFilePermissions.fromString("rwx------"));
            return result;
        } catch (Exception failure) { throw new IllegalStateException("Private disposable fixture state is unavailable"); }
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class StorageConfiguration {
        @Bean(destroyMethod = "close") @Primary
        com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseWalletRechargeCallbackRouter fixtureWalletCallbacks() {
            return new com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseWalletRechargeCallbackRouter(
                    new com.nexa.api.bootstrap.runtime.database.tenant.HikariTenantBusinessDatabaseDataSourceFactory(
                            reference -> TenantBusinessIntegrationFixture.isolatedWorkerCredentials(reference,
                                    "local-tenant-wallet-recharge-worker:", "nexa_wallet_recharge_worker"), 2), 2);
        }
        @Bean(destroyMethod = "close") @Primary
        com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorker fixtureCoordinateRetention(
                com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseBindingRegistry bindings,
                com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerScopeQuery scopes,
                com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorkerFactory workers) {
            return new com.nexa.api.bootstrap.runtime.database.tenant.TenantDriverCoordinateRetentionWorkerRouter(bindings,
                    new com.nexa.api.bootstrap.runtime.database.tenant.HikariTenantBusinessDatabaseDataSourceFactory(
                            reference -> TenantBusinessIntegrationFixture.isolatedWorkerCredentials(reference,
                                    "local-tenant-driver-coordinate-retention-worker:", "nexa_driver_coordinate_retention_worker"), 2),
                    scopes, 2, workers);
        }
        @Bean(destroyMethod = "close") DisposableTenantObjectStorage disposableObjectStorage() throws Exception {
            Path directory = Files.createDirectory(STATE.resolve("object-storage"));
            objects = new DisposableTenantObjectStorage(directory);
            return objects;
        }
        @Bean @Primary TenantDocumentStorageResolver liveFixtureStorage(DisposableTenantObjectStorage fixture) {
            return fixture::bind;
        }
    }
}
