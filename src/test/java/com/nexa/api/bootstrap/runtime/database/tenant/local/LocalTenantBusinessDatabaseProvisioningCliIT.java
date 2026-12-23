package com.nexa.api.bootstrap.runtime.database.tenant.local;

import com.nexa.api.bootstrap.runtime.database.tenant.TenantBusinessDatabaseReadinessVerifier;
import com.nexa.api.support.DeliveryAcceptanceEvidenceFixture;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.FlywayException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PostgreSQL-backed checks for the local Tenant database provisioning path. */
@Testcontainers(disabledWithoutDocker = true)
@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
class LocalTenantBusinessDatabaseProvisioningCliIT {
	private static final String MIGRATOR_PASSWORD = "tenant-migrator-only-test-password";
	private static final String RUNTIME_PASSWORD = "tenant-runtime-only-test-password";
	private static final String POLICY_SNAPSHOT_WRITER_PASSWORD = "tenant-policy-snapshot-writer-test-password";
	private static final String DOCUMENTS_WORKER_PASSWORD = "tenant-documents-worker-test-password";
	private static final String PAYMENTS_WORKER_PASSWORD = "tenant-payments-worker-test-password";
	private static final String TRACEABILITY_WORKER_PASSWORD = "tenant-traceability-worker-test-password";
	private static final String RESERVATION_EXPIRY_WORKER_PASSWORD = "tenant-reservation-expiry-worker-test-password";

	@Container
	private static final PostgreSQLContainer DATABASE = new PostgreSQLContainer("postgres:18.4-alpine")
			.withDatabaseName("nexa_tenant_business")
			.withUsername("nexa_tenant_bootstrap_admin")
			.withPassword("tenant-bootstrap-only-test-password");

	@Test
	void localProvisioningMigratesFreshDatabaseAndVerifiesRuntimeScope(@TempDir Path tempDirectory) throws Exception {
		try (Connection admin = DriverManager.getConnection(
				DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
			Statement statement = admin.createStatement()) {
			statement.execute("CREATE ROLE nexa_migrator LOGIN NOINHERIT PASSWORD '" + MIGRATOR_PASSWORD
					+ "' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
			statement.execute("CREATE ROLE nexa_runtime LOGIN NOINHERIT PASSWORD '" + RUNTIME_PASSWORD
					+ "' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
			statement.execute("CREATE ROLE nexa_policy_snapshot_writer LOGIN PASSWORD '"
					+ POLICY_SNAPSHOT_WRITER_PASSWORD
					+ "' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
			statement.execute("CREATE ROLE nexa_business_documents_worker LOGIN PASSWORD '"
					+ DOCUMENTS_WORKER_PASSWORD
					+ "' NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
			statement.execute("CREATE ROLE nexa_payments_worker LOGIN PASSWORD '"
					+ PAYMENTS_WORKER_PASSWORD
					+ "' NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
			statement.execute("CREATE ROLE nexa_business_traceability_worker LOGIN PASSWORD '"
					+ TRACEABILITY_WORKER_PASSWORD
					+ "' NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
			statement.execute("CREATE ROLE nexa_warehouse_reservation_expiry_worker LOGIN PASSWORD '"
					+ RESERVATION_EXPIRY_WORKER_PASSWORD
					+ "' NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
			statement.execute("CREATE ROLE nexa_driver_coordinate_retention_worker LOGIN PASSWORD '"
					+ RESERVATION_EXPIRY_WORKER_PASSWORD
					+ "' NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS");
			statement.execute("GRANT CONNECT, CREATE ON DATABASE nexa_tenant_business TO nexa_migrator");
			statement.execute("GRANT CONNECT ON DATABASE nexa_tenant_business TO nexa_runtime, nexa_policy_snapshot_writer, "
					+ "nexa_business_documents_worker, nexa_payments_worker, nexa_business_traceability_worker, "
					+ "nexa_warehouse_reservation_expiry_worker");
			statement.execute("REVOKE CONNECT, TEMPORARY ON DATABASE nexa_tenant_business FROM PUBLIC");
			statement.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
			statement.execute("GRANT CREATE ON SCHEMA public TO nexa_migrator");
		}

		UUID tenantId = UUID.randomUUID();
		UUID workspaceId = UUID.randomUUID();
		UUID databaseIdentity = UUID.randomUUID();
		String credentialReference = "local-tenant-db:" + UUID.randomUUID();
		Path tenantDirectory = tempDirectory.resolve(tenantId.toString());
		Files.createDirectory(tenantDirectory);
		Files.setPosixFilePermissions(tempDirectory, privateDirectoryPermissions());
		Files.setPosixFilePermissions(tenantDirectory, privateDirectoryPermissions());
		int mappedPort = DATABASE.getMappedPort(5432);
		String jdbcUrl = "jdbc:postgresql://127.0.0.1:" + mappedPort + "/nexa_tenant_business";
		writePrivateFile(tenantDirectory.resolve("migrator.properties"),
				"jdbc-url=" + jdbcUrl + "\nusername=nexa_migrator\npassword=" + MIGRATOR_PASSWORD + "\n");
		writePrivateFile(tenantDirectory.resolve("credentials.properties"),
				"credential-secret-reference=" + credentialReference + "\njdbc-url=" + jdbcUrl
						+ "\napi-jdbc-url=jdbc:postgresql://tenant-db-" + tenantId
						+ ":5432/nexa_tenant_business\nusername=nexa_runtime\npassword=" + RUNTIME_PASSWORD + "\n");
		writePrivateFile(tenantDirectory.resolve("state.properties"), "tenant-id=" + tenantId
				+ "\nworkspace-id=" + workspaceId + "\ndatabase-identity=" + databaseIdentity
				+ "\ncredential-secret-reference=" + credentialReference + "\ndatabase-port=" + mappedPort + "\n");
		writePrivateFile(tenantDirectory.resolve("policy-snapshot-writer.properties"),
				"jdbc-url=" + jdbcUrl + "\napi-jdbc-url=jdbc:postgresql://tenant-db-" + tenantId
						+ ":5432/nexa_tenant_business\nusername=nexa_policy_snapshot_writer\npassword="
						+ POLICY_SNAPSHOT_WRITER_PASSWORD + "\n");

		migrateTenantDatabaseTo(jdbcUrl, "33");
		UUID secondWorkspaceId = UUID.randomUUID();
		UUID firstAccountId = UUID.randomUUID();
		UUID secondAccountId = UUID.randomUUID();
		UUID firstBuyerMembershipId = UUID.randomUUID();
		UUID secondBuyerMembershipId = UUID.randomUUID();
		seedIdentityAndScope(tenantId, workspaceId, databaseIdentity);
		seedWorkspaceScope(tenantId, secondWorkspaceId);
		seedLegacyIndividualBuyer(tenantId, workspaceId, firstAccountId, firstBuyerMembershipId);
		seedLegacyIndividualBuyer(tenantId, secondWorkspaceId, secondAccountId, secondBuyerMembershipId);
		migrateTenantDatabaseTo(jdbcUrl, "51");
		JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(
				jdbcUrl, DATABASE.getUsername(), DATABASE.getPassword()));
		var returns = seedLegacyDeliveryReturns(admin, tenantId, workspaceId);
		var otherReturns = seedLegacyDeliveryReturns(admin, tenantId, secondWorkspaceId);
		admin.update("UPDATE warehouse.inventory_lot SET reserved_quantity=2,version=7 WHERE id=?", returns.get("lot"));
		admin.update("UPDATE warehouse.inventory_lot SET stock_quantity=13 WHERE id=?", otherReturns.get("lot"));
		var legacyLots = admin.queryForList("SELECT * FROM warehouse.inventory_lot ORDER BY id");
		var legacyExpectations = admin.queryForList("SELECT * FROM warehouse.delivery_return_expectation ORDER BY sku_id");
		var legacyReceipts = admin.queryForList("SELECT * FROM warehouse.delivery_return_receipt ORDER BY id");
		var legacyImages = admin.queryForList("""
				SELECT tenant_id, workspace_id, family_id, id, sort_order, content_type, alt_text,
				       encode(image_bytes,'hex') AS body, command_key_sha256, request_sha256, removed_at
				FROM catalog_management.product_family_image ORDER BY family_id, sort_order
				""");

		// A disagreement within one historical attempt must abort the whole migration.
		admin.update("UPDATE warehouse.delivery_return_expectation SET order_number='MISMATCH' WHERE sku_id=?",
				returns.get("otherSku"));
		assertThatThrownBy(() -> migrateTenantDatabaseTo(jdbcUrl, "52")).isInstanceOf(FlywayException.class)
				.rootCause().isInstanceOfSatisfying(java.sql.SQLException.class,
						error -> assertThat(error.getSQLState()).isEqualTo("23505"));
		assertThat(admin.queryForObject("SELECT to_regclass('warehouse.delivery_return_attempt') IS NULL", Boolean.class))
				.isTrue();
		assertThat(admin.queryForObject("""
				SELECT bool_and(relforcerowsecurity) FROM pg_class WHERE oid IN
				    ('warehouse.delivery_return_expectation'::regclass, 'warehouse.delivery_return_receipt'::regclass)
				""", Boolean.class)).isTrue();
		admin.update("UPDATE warehouse.delivery_return_expectation SET order_number='ORDER-52' WHERE sku_id=?",
				returns.get("otherSku"));
		assertThat(admin.queryForList("SELECT * FROM warehouse.delivery_return_expectation ORDER BY sku_id"))
				.isEqualTo(legacyExpectations);

		migrateTenantDatabaseTo(jdbcUrl, "54");
		var delivery = DeliveryAcceptanceEvidenceFixture.seed(admin, tenantId, workspaceId, firstAccountId, firstBuyerMembershipId);
		var otherDelivery = DeliveryAcceptanceEvidenceFixture.seed(admin, tenantId, secondWorkspaceId, secondAccountId,
				secondBuyerMembershipId);
		seedDeliveryLinesAndEvents(admin, delivery, returns);
		seedDeliveryLinesAndEvents(admin, otherDelivery, otherReturns);
		var legacyDeliveryLines = deliveryLinesAndEvents(admin);
		seedPaymentHistory(admin, delivery);
		seedPaymentHistory(admin, otherDelivery);
		var legacyPaymentHistory = paymentHistory(admin);
		var legacyDeliveryEvidence = deliveryEvidence(admin);
		migrateTenantDatabaseTo(jdbcUrl, "55");
		seedCatalogAndDocuments(admin, returns, firstAccountId, firstBuyerMembershipId, "12.3456");
		seedCatalogAndDocuments(admin, otherReturns, secondAccountId, secondBuyerMembershipId, "98.7654");
		seedHistoricalProductPrice(admin, returns);
		seedHistoricalProductPrice(admin, otherReturns);
		var legacyProductPrices = admin.queryForList("SELECT * FROM catalog_management.product_price ORDER BY id");
		seedHistoricalProductAsset(admin, returns);
		seedHistoricalProductAsset(admin, otherReturns);
		var legacyProductAssets = admin.queryForList("SELECT * FROM catalog_management.product_asset_reference ORDER BY id");
		seedHistoricalCommitmentLine(admin, returns, firstAccountId);
		seedHistoricalCommitmentLine(admin, otherReturns, secondAccountId);
		var legacyCommitmentLines = admin.queryForList("SELECT * FROM sales.commercial_commitment_line ORDER BY id");
		seedHistoricalDraftLines(admin, returns, firstAccountId, firstBuyerMembershipId);
		seedHistoricalDraftLines(admin, otherReturns, secondAccountId, secondBuyerMembershipId);
		var legacyDraftLines = draftLines(admin);
		var legacyCatalogAndDocuments = catalogAndDocuments(admin);
		var legacyBacking = inventoryBacking(admin);
		var legacyPromotionTargets = promotionTargets(admin);
		var legacyAllocationEvents = admin.queryForList("SELECT * FROM warehouse.physical_allocation_event ORDER BY id");
		seedPushDeliveryHistory(admin, delivery);
		seedPushDeliveryHistory(admin, otherDelivery);
		var legacyPushDeliveryHistory = pushDeliveryHistory(admin);
		assertThatCode(() -> LocalTenantBusinessDatabaseProvisioningCli.migrate(
				tenantDirectory, tenantId, workspaceId, databaseIdentity)).doesNotThrowAnyException();
		try (Connection connection = DriverManager.getConnection(
				DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
			Statement statement = connection.createStatement();
			var result = statement.executeQuery("SELECT version FROM public.flyway_schema_history "
					+ "WHERE success ORDER BY installed_rank DESC LIMIT 1")) {
			assertThat(result.next()).isTrue();
			assertThat(result.getString(1)).isEqualTo(TenantBusinessDatabaseMigrationRequirements.load()
					.requiredVersions().stream()
					.max(java.util.Comparator.comparingInt(Integer::parseInt)).orElseThrow());
		}
		assertLegacyMembershipBackfills(firstAccountId, secondAccountId);
		assertThat(admin.queryForList("""
				SELECT h.tenant_id, h.workspace_id, e.attempt_id, e.sku_id, h.allocation_id, h.order_number, e.quantity
				FROM warehouse.delivery_return_expectation e
				JOIN warehouse.delivery_return_attempt h USING (attempt_id)
				ORDER BY e.sku_id
				""")).isEqualTo(legacyExpectations);
		assertThat(admin.queryForList("SELECT * FROM warehouse.delivery_return_receipt ORDER BY id"))
				.isEqualTo(legacyReceipts);
		assertThat(admin.queryForList("SELECT * FROM warehouse.inventory_lot ORDER BY id")).isEqualTo(legacyLots);
		assertThat(admin.queryForList("""
				SELECT attname FROM pg_attribute
				WHERE attrelid='warehouse.inventory_lot_record'::regclass AND attnum>0 AND NOT attisdropped
				""", String.class)).doesNotContain("tenant_id", "workspace_id", "warehouse_id", "sku_id", "batch_number");
		assertThat(admin.queryForList("""
				SELECT f.tenant_id, f.workspace_id, i.family_id, i.id, i.sort_order, i.content_type, i.alt_text,
				       encode(i.image_bytes,'hex') AS body, i.command_key_sha256, i.request_sha256, i.removed_at
				FROM catalog_management.product_family_image i
				JOIN catalog_management.product_family f ON f.id=i.family_id
				ORDER BY i.family_id, i.sort_order
				""")).isEqualTo(legacyImages);
		assertDeliveryReturnScope(jdbcUrl, tenantId, workspaceId, secondWorkspaceId, returns, otherReturns);
		assertMigratedInventoryLot(jdbcUrl, admin, returns, otherReturns);
		assertThat(deliveryEvidence(admin)).isEqualTo(legacyDeliveryEvidence);
		assertThat(deliveryLinesAndEvents(admin)).isEqualTo(legacyDeliveryLines);
		assertThat(paymentHistory(admin)).isEqualTo(legacyPaymentHistory);
		assertThat(pushDeliveryHistory(admin)).isEqualTo(legacyPushDeliveryHistory);
		assertPushDeliveryScope(jdbcUrl, delivery, otherDelivery);
		assertPaymentHistoryScope(jdbcUrl, delivery, otherDelivery);
		assertDeliveryLineScope(jdbcUrl, admin, delivery, otherDelivery);
		assertMigratedDeliveryEvidence(jdbcUrl, admin, delivery, otherDelivery);
		assertThat(catalogAndDocuments(admin)).isEqualTo(legacyCatalogAndDocuments);
		assertThat(admin.queryForList("SELECT * FROM catalog_management.product_price ORDER BY id")).isEqualTo(legacyProductPrices);
		assertHistoricalProductPriceScope(jdbcUrl, returns, otherReturns);
		assertThat(admin.queryForList("SELECT * FROM catalog_management.product_asset_reference ORDER BY id")).isEqualTo(legacyProductAssets);
		assertHistoricalProductAssetScope(jdbcUrl, returns, otherReturns);
		assertThat(admin.queryForList("SELECT * FROM sales.commercial_commitment_line ORDER BY id")).isEqualTo(legacyCommitmentLines);
		assertHistoricalCommitmentLineScope(jdbcUrl, returns, otherReturns);
		assertThat(draftLines(admin)).isEqualTo(legacyDraftLines);
		assertHistoricalDraftLineScope(jdbcUrl, returns, otherReturns);
		assertCatalogAndDocumentScope(jdbcUrl, admin, returns, otherReturns);
		assertThat(inventoryBacking(admin)).isEqualTo(legacyBacking);
		assertInventoryBackingScope(jdbcUrl, admin, returns, otherReturns);
		assertThat(promotionTargets(admin)).isEqualTo(legacyPromotionTargets);
		assertPromotionTargetScope(jdbcUrl, admin, returns, otherReturns);
		assertThat(admin.queryForList("SELECT * FROM warehouse.physical_allocation_event ORDER BY id")).isEqualTo(legacyAllocationEvents);
		assertAllocationEventScope(jdbcUrl, returns, otherReturns);
		com.nexa.api.support.NormalizationAudit.verify(admin, "commercial", Set.of(
				"warehouse.delivery_return_expectation", "catalog_management.product_family_image",
				"warehouse.inventory_lot_record", "logistics.delivery_handoff_token_record",
				"logistics.buyer_receipt_record", "catalog_management.price_list_item_record",
				"catalog_management.promotion_sku_record", "business_documents.business_document_record",
				"catalog_management.product_variant_record", "catalog_management.product_variant_code_key",
				"warehouse.inventory_backing_line_record", "warehouse.inventory_backing_position_record",
				"catalog_management.sku_price_record", "catalog_management.promotion_category_record",
				"catalog_management.promotion_product_record", "catalog_management.promotion_client_account_record",
				"catalog_management.promotion_rule_record", "sales.purchase_request_event_record",
				"sales.sales_order_event_record", "logistics.dispatch_event_record", "logistics.fulfillment_event_record",
				"warehouse.physical_allocation_event_record", "warehouse.inventory_transfer_history_record",
				"logistics.delivery_load_event_record", "logistics.delivery_attempt_line_record",
				"logistics.continuation_delivery_line_record", "logistics.delivery_event_record",
				"payments.payment_attempt_record", "payments.payment_event_record",
				"notifications.push_delivery_claim_record", "notifications.push_delivery_attempt_record",
                "catalog_management.product_price_record", "catalog_management.product_asset_reference_record", "sales.commercial_commitment_line_record", "sales.manual_sales_order_draft_line_record",
                "sales.purchase_request_draft_line_record"));
		assertThatCode(() -> LocalTenantBusinessDatabaseProvisioningCli.verify(
				tenantDirectory, tenantId, workspaceId, databaseIdentity, credentialReference))
				.doesNotThrowAnyException();
		assertRoleInheritanceRejected(tenantDirectory, tenantId, workspaceId, databaseIdentity,
				credentialReference, "nexa_runtime");
		assertRoleInheritanceRejected(tenantDirectory, tenantId, workspaceId, databaseIdentity,
				credentialReference, "nexa_migrator");
		assertUnexpectedColumnGrantsRejected();
	}

	private static void assertAllocationEventScope(String jdbcUrl, Map<String, UUID> ids,
			Map<String, UUID> other) throws Exception {
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM warehouse.physical_allocation_event", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM warehouse.physical_allocation_event", UUID.class))
					.containsExactly(ids.get("allocationEvent"));
			assertThat(scoped.update("UPDATE warehouse.physical_allocation_event SET reason='foreign' WHERE id=?",
					other.get("allocationEvent"))).isZero();
			assertSqlState("23503", () -> scoped.update("""
					INSERT INTO warehouse.physical_allocation_event (id,tenant_id,workspace_id,physical_allocation_id,event_type,actor_membership_id,occurred_at)
					VALUES (?,?,?,?,'CONSUMED',?,now())
					""", UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), other.get("allocation"), ids.get("actor")));
		}
	}

	private static void seedPushDeliveryHistory(JdbcTemplate admin, Map<String, UUID> ids) {
		for (String key : Set.of("pushSubscription", "pushEvent", "pushAttempt", "pushToken", "pushUser")) {
			ids.put(key, UUID.randomUUID());
		}
		var sql = new NamedParameterJdbcTemplate(admin.getDataSource());
		sql.update("""
				INSERT INTO notifications.push_subscription
				    (id,tenant_id,workspace_id,recipient_membership_id,user_id,surface,installation_id,platform,
				     provider_token_hash,status,created_at,updated_at,last_seen_at,version)
				VALUES (:pushSubscription,:tenant,:workspace,:buyer,:pushUser,'PORTAL',
				    :pushSubscription::text,'ANDROID',repeat('a',64),'ENABLED',now(),now(),now(),0)
				""", ids);
		sql.update("""
				INSERT INTO notifications.push_delivery_claim
				    (tenant_id,workspace_id,subscription_id,event_id,delivery_key,status,claim_token,lease_until,created_at,updated_at)
				VALUES (:tenant,:workspace,:pushSubscription,:pushEvent,'fixture-v65','CLAIMED',:pushToken,
				    now()+interval '5 minutes',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO notifications.push_delivery_attempt
				    (id,tenant_id,workspace_id,subscription_id,event_id,event_type,status,provider_code,
				     error,attempt_number,created_at)
				VALUES (:pushAttempt,:tenant,:workspace,:pushSubscription,:pushEvent,'SALES_ORDER_CONFIRMED','RETRYABLE',
				    'FIXTURE','historical details',1,now())
				""", ids);
	}

	private static Map<String, java.util.List<Map<String, Object>>> pushDeliveryHistory(JdbcTemplate jdbc) {
		return Map.of("claims", jdbc.queryForList("SELECT * FROM notifications.push_delivery_claim ORDER BY subscription_id,event_id"),
				"attempts", jdbc.queryForList("SELECT * FROM notifications.push_delivery_attempt ORDER BY id"));
	}

	private static void assertPushDeliveryScope(String jdbcUrl, Map<String, UUID> ids, Map<String, UUID> other) throws Exception {
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM notifications.push_delivery_attempt", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT subscription_id FROM notifications.push_delivery_claim", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM notifications.push_delivery_attempt", UUID.class))
					.containsExactly(ids.get("pushAttempt"));
			assertThat(scoped.queryForList("SELECT subscription_id FROM notifications.push_delivery_claim", UUID.class))
					.containsExactly(ids.get("pushSubscription"));
			assertThat(scoped.update("UPDATE notifications.push_delivery_claim SET lease_until=now() WHERE subscription_id=?",
					other.get("pushSubscription"))).isZero();
			assertSqlState("23503", () -> scoped.update("""
					INSERT INTO notifications.push_delivery_claim
					    (tenant_id,workspace_id,subscription_id,event_id,delivery_key,status,lease_until,created_at,updated_at)
					VALUES (?,?,?,?,'foreign','CLAIMED',now(),now(),now())
					""", ids.get("tenant"), ids.get("workspace"), other.get("pushSubscription"), UUID.randomUUID()));
			assertSqlState("23505", () -> scoped.update("""
					INSERT INTO notifications.push_delivery_attempt
					    (id,tenant_id,workspace_id,subscription_id,event_id,event_type,status,provider_code,attempt_number,created_at)
					VALUES (?,?,?,?,?,'SALES_ORDER_CONFIRMED','RETRYABLE','FIXTURE',1,now())
					""", UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), ids.get("pushSubscription"), ids.get("pushEvent")));
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					UUID.randomUUID().toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM notifications.push_delivery_attempt", UUID.class)).isEmpty();
		}
	}

	private static void seedPaymentHistory(JdbcTemplate admin, Map<String, UUID> ids) {
		for (String key : Set.of("receivable", "payment", "paymentAttempt", "paymentEvent")) {
			ids.put(key, UUID.randomUUID());
		}
		var sql = new NamedParameterJdbcTemplate(admin.getDataSource());
		sql.update("""
				INSERT INTO payments.receivable (id,tenant_id,workspace_id,client_account_id,subject_type,subject_id,
				    receivable_number,currency,amount,amount_paid,due_at,status,created_at,updated_at)
				VALUES (:receivable,:tenant,:workspace,:account,'SALES_ORDER',:order,'REC-V64','PEN',20,20,
				    now()+interval '1 day','PAID',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO payments.payment (id,tenant_id,workspace_id,client_account_id,receivable_id,
				    created_by_membership_id,method,status,amount,currency,idempotency_key,created_at,updated_at)
				VALUES (:payment,:tenant,:workspace,:account,:receivable,:buyer,'CARD_STRIPE','SUCCEEDED',20,'PEN',
				    'payment-v64',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO payments.payment_attempt (id,tenant_id,workspace_id,payment_id,attempt_number,status,
				    provider_reference,failure_code,failure_detail,created_at)
				VALUES (:paymentAttempt,:tenant,:workspace,:payment,1,'FAILED','fixture-transaction','DECLINED','historical detail',now())
				""", ids);
		sql.update("""
				INSERT INTO payments.payment_event (id,tenant_id,workspace_id,payment_id,event_type,event_key,occurred_at)
				VALUES (:paymentEvent,:tenant,:workspace,:payment,'PAYMENT_SUCCEEDED','payment-event-v64',now())
				""", ids);
	}

	private static Map<String, java.util.List<Map<String, Object>>> paymentHistory(JdbcTemplate jdbc) {
		return Map.of("attempts", jdbc.queryForList("SELECT * FROM payments.payment_attempt ORDER BY id"),
				"events", jdbc.queryForList("SELECT * FROM payments.payment_event ORDER BY id"));
	}

	private static void assertPaymentHistoryScope(String jdbcUrl, Map<String, UUID> ids, Map<String, UUID> other) throws Exception {
		try (Connection worker = DriverManager.getConnection(jdbcUrl, "nexa_payments_worker", PAYMENTS_WORKER_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(worker, true));
			assertThat(scoped.queryForList("SELECT payment_id FROM payments.payment_event_record", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT payment_id FROM payments.payment_event_record", UUID.class)).containsExactly(ids.get("payment"));
			assertThat(scoped.queryForList("SELECT payment_id FROM payments.payment_attempt_record", UUID.class)).containsExactly(ids.get("payment"));
			assertSqlState("42501", () -> scoped.queryForList("SELECT event_type FROM payments.payment_event_record", String.class));
			assertSqlState("42501", () -> scoped.queryForList("SELECT failure_detail FROM payments.payment_attempt_record", String.class));
			assertSqlState("42501", () -> scoped.update("""
					INSERT INTO payments.payment_attempt_record (id,payment_id,attempt_number,status,created_at)
					VALUES (?,?,2,'SUCCEEDED',now())
					""", UUID.randomUUID(), other.get("payment")));
			assertThat(scoped.update("""
					INSERT INTO payments.payment_attempt_record (id,payment_id,attempt_number,status,created_at)
					VALUES (?,?,2,'SUCCEEDED',now())
					""", UUID.randomUUID(), ids.get("payment"))).isEqualTo(1);
			assertThat(scoped.update("""
					INSERT INTO payments.payment_event_record (id,payment_id,event_type,event_key,occurred_at)
					VALUES (?,?,'PAYMENT_SUCCEEDED','payment-event-v64',now()) ON CONFLICT (payment_id,event_key) DO NOTHING
					""", UUID.randomUUID(), ids.get("payment"))).isZero();
		}
	}

	private static void seedDeliveryLinesAndEvents(JdbcTemplate admin, Map<String, UUID> delivery,
			Map<String, UUID> inventory) {
		for (String key : Set.of("fulfillment", "fulfillmentLine", "attemptLine", "continuation", "continuationLine", "event")) {
			delivery.put(key, UUID.randomUUID());
		}
		var args = new HashMap<>(delivery);
		args.put("allocation", inventory.get("allocation"));
		args.put("sku", inventory.get("sku"));
		var sql = new NamedParameterJdbcTemplate(admin.getDataSource());
		sql.update("""
				INSERT INTO logistics.fulfillment
				    (id,tenant_id,workspace_id,sales_order_id,physical_allocation_id,status,planned_at,created_at,updated_at,actor_membership_id)
				VALUES (:fulfillment,:tenant,:workspace,:order,:allocation,'COMPLETED',now(),now(),now(),:issuer)
				""", args);
		sql.update("""
				INSERT INTO logistics.fulfillment_line
				    (id,tenant_id,workspace_id,fulfillment_id,sku_id,physical_allocation_id,catalog_item_id,ordered_quantity,unit,created_at)
				VALUES (:fulfillmentLine,:tenant,:workspace,:fulfillment,:sku,:allocation,'FIXTURE-V63',5,'UNIT',now())
				""", args);
		sql.update("""
				INSERT INTO logistics.delivery_attempt_line
				    (id,tenant_id,workspace_id,delivery_attempt_id,catalog_item_id,quantity,unit,created_at,
				     fulfillment_line_id,sku_id,attempted_quantity,received_quantity)
				VALUES (:attemptLine,:tenant,:workspace,:terminal,'FIXTURE-V63',5,'UNIT',now(),:fulfillmentLine,:sku,5,1.2500)
				""", args);
		sql.update("""
				INSERT INTO logistics.continuation_delivery
				    (id,tenant_id,workspace_id,source_delivery_id,sales_order_id,client_account_id,status,created_at,updated_at)
				VALUES (:continuation,:tenant,:workspace,:delivery,:order,:account,'OPEN',now(),now())
				""", args);
		sql.update("""
				INSERT INTO logistics.continuation_delivery_line
				    (id,tenant_id,workspace_id,continuation_delivery_id,catalog_item_id,quantity,unit,created_at,fulfillment_line_id,sku_id)
				VALUES (:continuationLine,:tenant,:workspace,:continuation,'FIXTURE-V63',3.7500,'UNIT',now(),:fulfillmentLine,:sku)
				""", args);
		sql.update("""
				INSERT INTO logistics.delivery_event
				    (id,tenant_id,workspace_id,delivery_id,event_type,actor_membership_id,reason,occurred_at,attempt_id)
				VALUES (:event,:tenant,:workspace,:delivery,'DELIVERED',:issuer,'Historical event',now(),:terminal)
				""", args);
	}

	private static Map<String, java.util.List<Map<String, Object>>> deliveryLinesAndEvents(JdbcTemplate jdbc) {
		return Map.of("attemptLines", jdbc.queryForList("SELECT * FROM logistics.delivery_attempt_line ORDER BY id"),
				"continuationLines", jdbc.queryForList("SELECT * FROM logistics.continuation_delivery_line ORDER BY id"),
				"events", jdbc.queryForList("SELECT * FROM logistics.delivery_event ORDER BY id"));
	}

	private static void assertDeliveryLineScope(String jdbcUrl, JdbcTemplate admin, Map<String, UUID> ids,
			Map<String, UUID> other) throws Exception {
		assertSqlState("23503", () -> admin.update("""
				INSERT INTO logistics.delivery_attempt_line_record
				    (id,delivery_attempt_id,catalog_item_id,quantity,unit,created_at,fulfillment_line_id)
				VALUES (?,?, 'CROSS-WORKSPACE',1,'UNIT',now(),?)
				""", UUID.randomUUID(), ids.get("terminal"), other.get("fulfillmentLine")));
		assertSqlState("23503", () -> admin.update("""
				INSERT INTO logistics.continuation_delivery_line_record
				    (id,continuation_delivery_id,catalog_item_id,quantity,unit,created_at,fulfillment_line_id)
				VALUES (?,?, 'CROSS-WORKSPACE',1,'UNIT',now(),?)
				""", UUID.randomUUID(), ids.get("continuation"), other.get("fulfillmentLine")));
		assertSqlState("23505", () -> admin.update("""
				INSERT INTO logistics.delivery_attempt_line_record
				    (id,delivery_attempt_id,catalog_item_id,quantity,unit,created_at)
				VALUES (?,?, 'FIXTURE-V63',1,'UNIT',now())
				""", UUID.randomUUID(), ids.get("terminal")));
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM logistics.delivery_attempt_line", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT id FROM logistics.continuation_delivery_line", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT id FROM logistics.delivery_event", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM logistics.delivery_attempt_line", UUID.class)).containsExactly(ids.get("attemptLine"));
			assertThat(scoped.queryForList("SELECT id FROM logistics.continuation_delivery_line", UUID.class)).containsExactly(ids.get("continuationLine"));
			assertThat(scoped.queryForList("SELECT id FROM logistics.delivery_event", UUID.class)).containsExactly(ids.get("event"));
			assertSqlState("23503", () -> scoped.update("""
					INSERT INTO logistics.delivery_event(id,tenant_id,workspace_id,delivery_id,event_type,actor_membership_id,occurred_at)
					VALUES (?,?,?,?,'DELIVERED',?,now())
					""", UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), other.get("delivery"), ids.get("issuer")));
		}
	}

	private static Map<String, java.util.List<Map<String, Object>>> promotionTargets(JdbcTemplate jdbc) {
		return Map.of("categories", jdbc.queryForList("SELECT * FROM catalog_management.promotion_category ORDER BY promotion_id,category_id"),
				"products", jdbc.queryForList("SELECT * FROM catalog_management.promotion_product ORDER BY promotion_id,product_id"),
				"customers", jdbc.queryForList("SELECT * FROM catalog_management.promotion_client_account ORDER BY promotion_id,client_account_id"),
				"rules", jdbc.queryForList("SELECT * FROM catalog_management.promotion_rule ORDER BY id"));
	}

	private static void assertPromotionTargetScope(String jdbcUrl, JdbcTemplate admin, Map<String, UUID> ids,
			Map<String, UUID> other) throws Exception {
		for (String relation : Set.of("promotion_category", "promotion_product", "promotion_client_account", "promotion_rule")) {
			assertThat(admin.queryForList("""
					SELECT attname FROM pg_attribute WHERE attrelid=CAST(? AS regclass) AND attnum>0 AND NOT attisdropped
					""", String.class, "catalog_management." + relation + "_record")).doesNotContain("tenant_id", "workspace_id");
		}
		assertSqlState("23503", () -> admin.update("""
				INSERT INTO catalog_management.promotion_category_record (promotion_id,category_id) VALUES (?,?)
				""", ids.get("promotion"), other.get("category")));
		assertSqlState("23503", () -> admin.update("""
				INSERT INTO catalog_management.promotion_product_record (promotion_id,product_id) VALUES (?,?)
				""", ids.get("promotion"), other.get("product")));
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(promotionTargets(scoped).values()).allSatisfy(rows -> assertThat(rows).isEmpty());
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(promotionTargets(scoped).values()).allSatisfy(rows -> assertThat(rows).hasSize(1));
			assertThat(scoped.queryForObject("SELECT rule_value FROM catalog_management.promotion_rule", String.class))
					.isEqualTo("25.50");
			assertThat(scoped.update("DELETE FROM catalog_management.promotion_rule WHERE id=?", other.get("promotionRule")))
					.isZero();
		}
	}

	private static Map<String, java.util.List<Map<String, Object>>> inventoryBacking(JdbcTemplate jdbc) {
		return Map.of("lines", jdbc.queryForList("SELECT * FROM warehouse.inventory_backing_line ORDER BY id"),
				"positions", jdbc.queryForList("SELECT * FROM warehouse.inventory_backing_position ORDER BY id"));
	}

	private static void assertInventoryBackingScope(String jdbcUrl, JdbcTemplate admin, Map<String, UUID> ids,
			Map<String, UUID> other) throws Exception {
		for (String relation : Set.of("warehouse.inventory_backing_line_record", "warehouse.inventory_backing_position_record")) {
			assertThat(admin.queryForList("""
					SELECT attname FROM pg_attribute WHERE attrelid=CAST(? AS regclass) AND attnum>0 AND NOT attisdropped
					""", String.class, relation)).doesNotContain("tenant_id", "workspace_id");
		}
		assertSqlState("23503", () -> admin.update("""
				UPDATE warehouse.inventory_backing_line_record SET sku_id=? WHERE id=?
				""", other.get("sku"), ids.get("backingLine")));
		assertSqlState("23503", () -> admin.update("""
				UPDATE warehouse.inventory_backing_position_record SET warehouse_id=? WHERE id=?
				""", other.get("warehouse"), ids.get("backingPosition")));
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM warehouse.inventory_backing_line", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT id FROM warehouse.inventory_backing_position", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM warehouse.inventory_backing_line", UUID.class))
					.containsExactly(ids.get("backingLine"));
			assertThat(scoped.queryForList("SELECT id FROM warehouse.inventory_backing_position", UUID.class))
					.containsExactly(ids.get("backingPosition"));
			assertThat(scoped.queryForObject("SELECT backed_quantity FROM warehouse.inventory_backing_line", BigDecimal.class))
					.isEqualByComparingTo("5");
			assertThat(scoped.queryForObject("SELECT quantity FROM warehouse.inventory_backing_position", BigDecimal.class))
					.isEqualByComparingTo("5");
			assertThat(scoped.update("UPDATE warehouse.inventory_backing_line SET backed_quantity=0 WHERE id=?", other.get("backingLine")))
					.isZero();
			assertSqlState("23503", () -> scoped.update("""
					INSERT INTO warehouse.inventory_backing_position (id,tenant_id,workspace_id,backing_line_id,warehouse_id,quantity,created_at)
					VALUES (?,?,?,?,?,1,now())
					""", UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), ids.get("backingLine"), other.get("warehouse")));
		}
	}

	private static void seedHistoricalDraftLines(JdbcTemplate admin, Map<String, UUID> ids, UUID account, UUID buyer) {
		for (String key : Set.of("manualDraft", "manualDraftLine", "purchaseDraft", "purchaseDraftLine")) {
			ids.put(key, UUID.randomUUID());
		}
		var args = new HashMap<String, Object>(ids);
		args.put("account", account);
		args.put("buyer", buyer);
		var sql = new NamedParameterJdbcTemplate(admin.getDataSource());
		sql.update("""
				INSERT INTO sales.manual_sales_order_draft (id,tenant_id,workspace_id,created_by_membership_id,client_account_id,created_at,updated_at)
				VALUES (:manualDraft,:tenant,:workspace,:actor,:account,now(),now())
				""", args);
		sql.update("""
				INSERT INTO sales.purchase_request_draft (id,tenant_id,workspace_id,buyer_membership_id,client_account_id,created_at,updated_at)
				VALUES (:purchaseDraft,:tenant,:workspace,:buyer,:account,now(),now())
				""", args);
		sql.update("""
				INSERT INTO sales.manual_sales_order_draft_line
				    (id,tenant_id,workspace_id,draft_id,sku_id,catalog_item_id,product_family_id,
				     product_family_code_snapshot,product_family_name_snapshot,sku_code_snapshot,presentation_snapshot,
				     unit_of_measure,quantity,base_unit_price,effective_unit_price,discount_amount,currency,availability_status,created_at,updated_at)
				VALUES (:manualDraftLine,:tenant,:workspace,:manualDraft,:sku,'FIXTURE',:family,
				    'HISTORICAL','Historical family','SKU','Fixture unit','UNIT',5.25,12.3456,10.1234,2.2222,'PEN','AVAILABLE',now(),now())
				""", args);
		sql.update("""
				INSERT INTO sales.purchase_request_draft_line
				    (id,tenant_id,workspace_id,draft_id,sku_id,sku_code_snapshot,presentation_snapshot,
				     quantity,unit,base_unit_price,effective_unit_price,discount_amount,currency,created_at,updated_at)
				VALUES (:purchaseDraftLine,:tenant,:workspace,:purchaseDraft,:sku,'SKU','Fixture unit',4.25,'UNIT',
				    12.3456,10.1234,2.2222,'PEN',now(),now())
				""", args);
	}

	private static Map<String, java.util.List<Map<String, Object>>> draftLines(JdbcTemplate jdbc) {
		return Map.of("manual", jdbc.queryForList("SELECT * FROM sales.manual_sales_order_draft_line ORDER BY id"),
				"purchase", jdbc.queryForList("SELECT * FROM sales.purchase_request_draft_line ORDER BY id"));
	}

	private static void assertHistoricalDraftLineScope(String jdbcUrl, Map<String, UUID> ids,
			Map<String, UUID> other) throws Exception {
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM sales.manual_sales_order_draft_line", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT id FROM sales.purchase_request_draft_line", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM sales.manual_sales_order_draft_line", UUID.class))
					.containsExactly(ids.get("manualDraftLine"));
			assertThat(scoped.queryForList("SELECT id FROM sales.purchase_request_draft_line", UUID.class))
					.containsExactly(ids.get("purchaseDraftLine"));
			assertSqlState("23503", () -> scoped.update("UPDATE sales.manual_sales_order_draft_line_record SET product_family_id=? WHERE id=?",
					other.get("family"), ids.get("manualDraftLine")));
			assertSqlState("23503", () -> scoped.update("UPDATE sales.purchase_request_draft_line_record SET sku_id=? WHERE id=?",
					other.get("sku"), ids.get("purchaseDraftLine")));
			assertThat(scoped.update("DELETE FROM sales.manual_sales_order_draft_line WHERE id=?", other.get("manualDraftLine"))).isZero();
			assertThat(scoped.update("DELETE FROM sales.purchase_request_draft_line WHERE id=?", other.get("purchaseDraftLine"))).isZero();
		}
	}

	private static void seedHistoricalCommitmentLine(JdbcTemplate admin, Map<String, UUID> ids, UUID account) {
		ids.put("historicalCommitment", UUID.randomUUID());
		ids.put("historicalCommitmentLine", UUID.randomUUID());
		admin.update("""
				INSERT INTO sales.commercial_commitment (id,tenant_id,workspace_id,client_account_id,status,created_at,updated_at,origin_type)
				VALUES (?,?,?,?,'ACTIVE',now(),now(),'DIRECT_ORDER')
				""", ids.get("historicalCommitment"), ids.get("tenant"), ids.get("workspace"), account);
		admin.update("""
				INSERT INTO sales.commercial_commitment_line
				    (id,tenant_id,workspace_id,commitment_id,sku_id,sku_code_snapshot,quantity,unit,currency,created_at,unit_price_amount)
				VALUES (?,?,?,?,?,'HISTORICAL-SKU',5.125,'UNIT','PEN',now(),12.3456)
				""", ids.get("historicalCommitmentLine"), ids.get("tenant"), ids.get("workspace"), ids.get("historicalCommitment"), ids.get("sku"));
	}

	private static void assertHistoricalCommitmentLineScope(String jdbcUrl, Map<String, UUID> ids,
			Map<String, UUID> other) throws Exception {
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM sales.commercial_commitment_line", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM sales.commercial_commitment_line", UUID.class))
					.containsExactly(ids.get("historicalCommitmentLine"));
			String insertLine = """
					INSERT INTO sales.commercial_commitment_line
					    (id,tenant_id,workspace_id,commitment_id,sku_id,sku_code_snapshot,quantity,unit,currency,created_at,unit_price_amount)
					VALUES (?,?,?,?,?,'FIXTURE',1,'UNIT','PEN',now(),12)
					""";
			assertSqlState("23503", () -> scoped.update(insertLine, UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"),
					ids.get("historicalCommitment"), other.get("sku")));
			assertSqlState("23503", () -> scoped.update(insertLine, UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"),
					other.get("historicalCommitment"), ids.get("sku")));
			assertSqlState("23505", () -> scoped.update(insertLine, UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"),
					ids.get("historicalCommitment"), ids.get("sku")));
			assertThat(scoped.update("DELETE FROM sales.commercial_commitment_line WHERE id=?",
					other.get("historicalCommitmentLine"))).isZero();
		}
	}

	private static void seedHistoricalProductAsset(JdbcTemplate admin, Map<String, UUID> ids) {
		ids.put("productAsset", UUID.randomUUID());
		admin.update("""
				INSERT INTO catalog_management.product_asset_reference
				    (id,tenant_id,workspace_id,product_id,asset_path,file_name,alt_text,sort_order)
				VALUES (?,?,?,?,'/catalog-items/historical.png','historical.png','Historical product image',7)
				""", ids.get("productAsset"), ids.get("tenant"), ids.get("workspace"), ids.get("product"));
	}

	private static void assertHistoricalProductAssetScope(String jdbcUrl, Map<String, UUID> ids,
			Map<String, UUID> other) throws Exception {
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM catalog_management.product_asset_reference", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM catalog_management.product_asset_reference", UUID.class))
					.containsExactly(ids.get("productAsset"));
			String insertAsset = """
					INSERT INTO catalog_management.product_asset_reference (id,tenant_id,workspace_id,product_id,asset_path,file_name,alt_text)
					VALUES (?,?,?,?,'/catalog-items/historical.png','historical.png','Fixture')
					""";
			assertSqlState("23505", () -> scoped.update(insertAsset, UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), ids.get("product")));
			assertSqlState("23503", () -> scoped.update(insertAsset, UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), other.get("product")));
			assertThat(scoped.update("DELETE FROM catalog_management.product_asset_reference WHERE id=?",
					other.get("productAsset"))).isZero();
		}
	}

	private static void seedHistoricalProductPrice(JdbcTemplate admin, Map<String, UUID> ids) {
		ids.put("currentProductPrice", UUID.randomUUID());
		ids.put("cancelledProductPrice", UUID.randomUUID());
		var sql = new NamedParameterJdbcTemplate(admin.getDataSource());
		sql.update("""
				INSERT INTO catalog_management.product_price
				    (id,tenant_id,workspace_id,product_id,amount,currency,valid_from,valid_until,
				     source_code,source_description,version,created_at,cancelled_at)
				VALUES (:currentProductPrice,:tenant,:workspace,:product,13.4567,'PEN',now()-interval '1 day',
				    now()+interval '1 year','V66','Historical product price',5,now(),null),
				    (:cancelledProductPrice,:tenant,:workspace,:product,9.25,'PEN',now()-interval '2 days',
				    now()+interval '1 day','V66','Cancelled product price',3,now()-interval '1 day',now())
				""", ids);
	}

	private static void assertHistoricalProductPriceScope(String jdbcUrl, Map<String, UUID> ids,
			Map<String, UUID> other) throws Exception {
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM catalog_management.product_price", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM catalog_management.product_price", UUID.class))
					.containsExactlyInAnyOrder(ids.get("currentProductPrice"), ids.get("cancelledProductPrice"));
			String insertPrice = """
					INSERT INTO catalog_management.product_price (id,tenant_id,workspace_id,product_id,amount,currency,valid_from,valid_until,created_at)
					VALUES (?,?,?,?,10,'PEN',now(),now()+interval '10 days',now())
					""";
			assertSqlState("23P01", () -> scoped.update(insertPrice, UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), ids.get("product")));
			assertSqlState("23503", () -> scoped.update(insertPrice, UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), other.get("product")));
			assertThat(scoped.update("UPDATE catalog_management.product_price SET cancelled_at=now() WHERE id=?",
					other.get("currentProductPrice"))).isZero();
			assertThat(scoped.update("UPDATE catalog_management.product_price SET cancelled_at=now() WHERE id=?",
					ids.get("currentProductPrice"))).isEqualTo(1);
			assertThat(scoped.update(insertPrice, UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), ids.get("product"))).isEqualTo(1);
		}
	}

	private static void seedCatalogAndDocuments(JdbcTemplate admin, Map<String, UUID> ids, UUID account,
			UUID membership, String price) {
		for (String key : Set.of("priceList", "priceItem", "promotion", "document", "replacement", "request", "subject", "variant", "basePrice", "cancelledPrice", "product", "promotionRule")) {
			ids.put(key, UUID.randomUUID());
		}
		Map<String, Object> args = new HashMap<>(ids);
		args.put("account", account);
		args.put("membership", membership);
		args.put("price", new BigDecimal(price));
		args.put("code", "V56-" + ids.get("workspace"));
		args.put("objectKey", "fixture/documents/" + ids.get("document") + ".pdf");
		var sql = new NamedParameterJdbcTemplate(admin.getDataSource());
		sql.update("""
				INSERT INTO catalog_management.product_variant
				    (id,tenant_id,workspace_id,family_id,variant_code,name,description,status,version,created_at,updated_at)
				VALUES (:variant,:tenant,:workspace,:family,'V58-STYLE','Historical variant','Fixture', 'ACTIVE',3,now(),now())
				""", args);
		sql.update("""
				UPDATE catalog_management.sellable_sku SET variant_id=:variant WHERE id=:sku
				""", args);
		sql.update("""
				INSERT INTO catalog_management.sku_price
				    (id,tenant_id,workspace_id,sku_id,amount,currency,valid_from,valid_until,source_code,source_description,version,created_at,cancelled_at)
				VALUES (:basePrice,:tenant,:workspace,:sku,:price,'PEN',now()-interval '1 day',now()+interval '1 year','V60','Historical base price',5,now(),null),
				       (:cancelledPrice,:tenant,:workspace,:sku,1.25,'PEN',now()-interval '2 days',now()+interval '1 day','V60','Cancelled base price',3,now()-interval '1 day',now())
				""", args);
		sql.update("""
				INSERT INTO catalog_management.price_list (price_list_id,tenant_id,workspace_id,code,name,currency,status,created_at,updated_at)
				VALUES (:priceList,:tenant,:workspace,:code,'Historical price','PEN','ACTIVE',now(),now())
				""", args);
		sql.update("""
				INSERT INTO catalog_management.price_list_item (item_id,tenant_id,workspace_id,price_list_id,sku_id,unit_price,currency,valid_from,valid_to)
				VALUES (:priceItem,:tenant,:workspace,:priceList,:sku,:price,'PEN',now()-interval '1 day',now()+interval '1 year')
				""", args);
		sql.update("""
				INSERT INTO catalog_management.promotion (id,tenant_id,workspace_id,slug,name,status,discount_type,discount_value,created_at,updated_at)
				VALUES (:promotion,:tenant,:workspace,:code,'Historical promotion','ACTIVE','PERCENTAGE',7.5,now(),now())
				""", args);
		sql.update("""
				INSERT INTO catalog_management.promotion_sku (promotion_id,tenant_id,workspace_id,sku_id)
				VALUES (:promotion,:tenant,:workspace,:sku)
				""", args);
		sql.update("""
				INSERT INTO catalog_management.product
				    (id,tenant_id,workspace_id,catalog_item_id,product_code,slug,name,description,category_id,brand_id,storage_temperature,status,created_at,updated_at)
				VALUES (:product,:tenant,:workspace,:code,:code,'v61-product','Historical promotion product','Fixture',:category,:brand,'AMBIENT','ACTIVE',now(),now())
				""", args);
		sql.update("""
				INSERT INTO catalog_management.promotion_category (promotion_id,tenant_id,workspace_id,category_id)
				VALUES (:promotion,:tenant,:workspace,:category)
				""", args);
		sql.update("""
				INSERT INTO catalog_management.promotion_product (promotion_id,tenant_id,workspace_id,product_id)
				VALUES (:promotion,:tenant,:workspace,:product)
				""", args);
		sql.update("""
				INSERT INTO catalog_management.promotion_client_account (promotion_id,tenant_id,workspace_id,client_account_id)
				VALUES (:promotion,:tenant,:workspace,:account)
				""", args);
		sql.update("""
				INSERT INTO catalog_management.promotion_rule (id,promotion_id,tenant_id,workspace_id,rule_type,rule_value)
				VALUES (:promotionRule,:promotion,:tenant,:workspace,'MIN_ORDER_AMOUNT','25.50')
				""", args);
		sql.update("""
				INSERT INTO business_documents.object_storage_object
				    (object_key,tenant_id,workspace_id,bucket_name,checksum_sha256,content_type,byte_size,private_object,created_at)
				VALUES (:objectKey,:tenant,:workspace,'disposable-fixture',repeat('a',64),'application/pdf',128,true,now())
				""", args);
		sql.update("""
				INSERT INTO business_documents.business_document
				    (id,tenant_id,workspace_id,client_account_id,subject_type,subject_id,document_type,document_number,
				     version,status,format,storage_object_key,checksum_sha256,content_type,byte_size,generated_at,created_at,updated_at)
				VALUES (:document,:tenant,:workspace,:account,'PAYMENT',:subject,'PAYMENT_RECEIPT','REC-V57',
				        1,'GENERATED','PDF',:objectKey,repeat('a',64),'application/pdf',128,now(),now(),now())
				""", args);
		sql.update("""
				INSERT INTO business_documents.business_document
				    (id,tenant_id,workspace_id,client_account_id,subject_type,subject_id,document_type,version,status,format,
				     replacement_of_document_id,created_at,updated_at)
				VALUES (:replacement,:tenant,:workspace,:account,'PAYMENT',:subject,'PAYMENT_RECEIPT',2,'REQUESTED','PDF',
				        :document,now(),now())
				""", args);
		sql.update("""
				INSERT INTO business_documents.document_generation_request
				    (id,tenant_id,workspace_id,requested_by_membership_id,document_id,subject_type,subject_id,document_type,format,status,idempotency_key,request_hash,requested_at)
				VALUES (:request,:tenant,:workspace,:membership,:replacement,'PAYMENT',:subject,'PAYMENT_RECEIPT','PDF','PENDING','v57-fixture',repeat('b',64),now())
				""", args);
	}

	private static Map<String, java.util.List<Map<String, Object>>> catalogAndDocuments(JdbcTemplate jdbc) {
		return Map.of("variants", jdbc.queryForList("SELECT * FROM catalog_management.product_variant ORDER BY id"),
				"skus", jdbc.queryForList("SELECT * FROM catalog_management.sellable_sku ORDER BY id"),
				"basePrices", jdbc.queryForList("SELECT * FROM catalog_management.sku_price ORDER BY id"),
				"prices", jdbc.queryForList("SELECT * FROM catalog_management.price_list_item ORDER BY item_id"),
				"promotions", jdbc.queryForList("SELECT * FROM catalog_management.promotion_sku ORDER BY promotion_id,sku_id"),
				"documents", jdbc.queryForList("SELECT * FROM business_documents.business_document ORDER BY id"),
				"objects", jdbc.queryForList("SELECT * FROM business_documents.object_storage_object ORDER BY object_key"),
				"requests", jdbc.queryForList("SELECT * FROM business_documents.document_generation_request ORDER BY id"));
	}

	private static void assertCatalogAndDocumentScope(String jdbcUrl, JdbcTemplate admin, Map<String, UUID> ids,
			Map<String, UUID> other) throws Exception {
		for (String relation : Set.of("catalog_management.price_list_item_record", "catalog_management.promotion_sku_record",
				"catalog_management.sku_price_record", "business_documents.business_document_record")) {
			assertThat(admin.queryForList("""
					SELECT attname FROM pg_attribute WHERE attrelid=CAST(? AS regclass) AND attnum>0 AND NOT attisdropped
					""", String.class, relation)).doesNotContain("tenant_id");
		}
		assertThat(admin.queryForList("""
				SELECT attname FROM pg_attribute WHERE attrelid='catalog_management.product_variant_record'::regclass
				  AND attnum>0 AND NOT attisdropped
				""", String.class)).doesNotContain("tenant_id", "workspace_id", "variant_code");
		assertSqlState("23503", () -> admin.update("""
				UPDATE catalog_management.sellable_sku SET variant_id=? WHERE id=?
				""", other.get("variant"), ids.get("sku")));
		assertSqlState("23503", () -> admin.update("""
				UPDATE catalog_management.product_variant_code_key SET workspace_id=? WHERE variant_id=?
				""", other.get("workspace"), ids.get("variant")));
		assertSqlState("23503", () -> admin.update("""
				UPDATE catalog_management.price_list_item_record SET sku_id=? WHERE item_id=?
				""", other.get("sku"), ids.get("priceItem")));
		assertSqlState("23503", () -> admin.update("""
				INSERT INTO catalog_management.promotion_sku_record (promotion_id,sku_id) VALUES (?,?)
				""", ids.get("promotion"), other.get("sku")));
		assertSqlState("23503", () -> admin.update("""
				UPDATE business_documents.business_document_record SET replacement_of_document_id=? WHERE id=?
				""", other.get("document"), ids.get("replacement")));
		assertSqlState("23503", () -> admin.update("""
				UPDATE business_documents.business_document_record SET storage_object_key=
				    (SELECT storage_object_key FROM business_documents.business_document_record WHERE id=?) WHERE id=?
				""", other.get("document"), ids.get("document")));
		assertSqlState("23503", () -> admin.update("""
				UPDATE business_documents.document_generation_request SET document_id=? WHERE id=?
				""", other.get("document"), ids.get("request")));
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			var scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT item_id FROM catalog_management.price_list_item", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT id FROM catalog_management.sku_price", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT id FROM business_documents.business_document", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					ids.get("tenant").toString(), ids.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT item_id FROM catalog_management.price_list_item", UUID.class))
					.containsExactly(ids.get("priceItem"));
			assertThat(scoped.queryForObject("SELECT unit_price FROM catalog_management.price_list_item", BigDecimal.class))
					.isEqualByComparingTo("12.3456");
			assertThat(scoped.queryForList("SELECT id FROM catalog_management.sku_price", UUID.class))
					.containsExactlyInAnyOrder(ids.get("basePrice"), ids.get("cancelledPrice"));
			assertThat(scoped.queryForObject("SELECT amount FROM catalog_management.sku_price WHERE cancelled_at IS NULL", BigDecimal.class))
					.isEqualByComparingTo("12.3456");
			String insertPrice = """
					INSERT INTO catalog_management.sku_price (id,tenant_id,workspace_id,sku_id,amount,currency,valid_from,valid_until,created_at)
					VALUES (?,?,?,?,10,'PEN',now(),now()+interval '10 days',now())
					""";
			assertSqlState("23P01", () -> scoped.update(insertPrice, UUID.randomUUID(), ids.get("tenant"),
					ids.get("workspace"), ids.get("sku")));
			assertSqlState("23503", () -> scoped.update(insertPrice, UUID.randomUUID(), ids.get("tenant"),
					ids.get("workspace"), other.get("sku")));
			assertThat(scoped.update("UPDATE catalog_management.sku_price SET cancelled_at=now() WHERE id=?", other.get("basePrice")))
					.isZero();
			assertThat(scoped.queryForList("SELECT id FROM catalog_management.product_variant", UUID.class))
					.containsExactly(ids.get("variant"));
			assertThat(scoped.queryForObject("SELECT variant_code FROM catalog_management.product_variant", String.class))
					.isEqualTo("V58-STYLE");
			assertSqlState("23505", () -> scoped.update("""
					INSERT INTO catalog_management.product_variant (id,tenant_id,workspace_id,family_id,variant_code,name,created_at,updated_at)
					VALUES (?,?,?,?, 'V58-STYLE','Duplicate variant code',now(),now())
					""", UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), ids.get("family")));
			assertSqlState("23503", () -> scoped.update("""
					INSERT INTO catalog_management.product_variant (id,tenant_id,workspace_id,family_id,variant_code,name,created_at,updated_at)
					VALUES (?,?,?,?, 'V58-FOREIGN','Foreign variant',now(),now())
					""", UUID.randomUUID(), ids.get("tenant"), ids.get("workspace"), other.get("family")));
			assertThat(scoped.queryForList("SELECT promotion_id FROM catalog_management.promotion_sku", UUID.class))
					.containsExactly(ids.get("promotion"));
			assertThat(scoped.queryForList("SELECT id FROM business_documents.business_document", UUID.class))
					.containsExactlyInAnyOrder(ids.get("document"), ids.get("replacement"));
			assertThat(scoped.update("UPDATE business_documents.business_document SET status='VOIDED' WHERE id=?",
					other.get("document"))).isZero();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false)", UUID.randomUUID().toString());
			assertThat(scoped.queryForList("SELECT item_id FROM catalog_management.price_list_item", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT id FROM business_documents.business_document", UUID.class)).isEmpty();
		}
	}

	private static Map<String, java.util.List<Map<String, Object>>> deliveryEvidence(JdbcTemplate jdbc) {
		return Map.of(
				"tokens", jdbc.queryForList("SELECT * FROM logistics.delivery_handoff_token ORDER BY id"),
				"receipts", jdbc.queryForList("SELECT * FROM logistics.buyer_receipt_fact ORDER BY id"),
				"pods", jdbc.queryForList("SELECT * FROM logistics.proof_of_delivery ORDER BY id"));
	}

	private static void assertMigratedDeliveryEvidence(String jdbcUrl, JdbcTemplate admin, Map<String, UUID> fixture,
			Map<String, UUID> other) throws Exception {
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			JdbcTemplate scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM logistics.delivery_handoff_token_record", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT id FROM logistics.buyer_receipt_record", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					fixture.get("tenant").toString(), fixture.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM logistics.delivery_handoff_token_record", UUID.class))
					.containsExactlyInAnyOrder(fixture.get("usedToken"), fixture.get("activeToken"));
			assertThat(scoped.queryForList("SELECT id FROM logistics.buyer_receipt_record", UUID.class))
					.containsExactly(fixture.get("receipt"));
			assertThat(scoped.queryForList("SELECT token_id FROM logistics.delivery_handoff_command", UUID.class))
					.containsExactlyInAnyOrder(fixture.get("activeToken"), fixture.get("usedToken"));
			assertThat(scoped.update("UPDATE logistics.delivery_handoff_token SET status='EXPIRED' WHERE id=?",
					other.get("activeToken"))).isZero();

			var sql = new NamedParameterJdbcTemplate(scoped.getDataSource());
			Map<String, UUID> args = new HashMap<>(fixture);
			args.put("foreignToken", other.get("usedToken"));
			args.put("foreignBuyer", other.get("buyer"));
			args.put("foreignReceipt", other.get("receipt"));
			args.put("candidate", UUID.randomUUID());
			String issueActive = """
					INSERT INTO logistics.delivery_handoff_token
					    (id,tenant_id,workspace_id,delivery_id,delivery_active_attempt_id,customer_account_id,
					     token_hash,issued_at,expires_at,issuer_membership_id,idempotency_key,request_hash,status,created_at)
					VALUES (:candidate,:tenant,:workspace,:claimedDelivery,:active,:account,repeat('1',64),now(),
					        now()+interval '5 minutes',:issuer,'separate-v55',repeat('2',64),'ACTIVE',now())
					""";
			args.put("claimedDelivery", fixture.get("delivery"));
			assertSqlState("23503", () -> sql.update(issueActive, args));
			args.put("claimedDelivery", fixture.get("activeDelivery"));
			assertSqlState("23505", () -> sql.update(issueActive, args));
			assertSqlState("23503", () -> sql.update("""
					INSERT INTO logistics.buyer_receipt_record
					    (id,delivery_attempt_id,buyer_membership_id,handoff_token_id,decision,driver_delivered_quantity,
					     accepted_quantity,occurred_at,idempotency_key,request_hash)
					VALUES (:candidate,:terminal,:buyer,:foreignToken,'ACCEPTED',1,1,now(),'foreign-token',repeat('a',64))
					""", args));
			assertSqlState("23503", () -> sql.update("""
					INSERT INTO logistics.buyer_receipt_record
					    (id,delivery_attempt_id,buyer_membership_id,handoff_token_id,decision,driver_delivered_quantity,
					     accepted_quantity,occurred_at,idempotency_key,request_hash)
					VALUES (:candidate,:terminal,:foreignBuyer,:usedToken,'ACCEPTED',1,1,now(),'foreign-buyer',repeat('a',64))
					""", args));
			assertSqlState("23503", () -> sql.update("""
					INSERT INTO logistics.proof_of_delivery
					    (id,tenant_id,workspace_id,dispatch_order_id,delivery_id,attempt_id,completed_at,status,created_at,
					     sealed_at,buyer_membership_id,buyer_receipt_fact_id)
					VALUES (:candidate,:tenant,:workspace,:dispatch,:delivery,:terminal,now(),'SEALED',now(),now(),
					        :foreignBuyer,:foreignReceipt)
					""", args));
			assertSqlState("23505", () -> sql.update("""
					INSERT INTO logistics.delivery_handoff_token
					    (id,tenant_id,workspace_id,delivery_id,delivery_attempt_id,customer_account_id,token_hash,
					     issued_at,expires_at,issuer_membership_id,idempotency_key,request_hash,status,created_at)
					VALUES (:candidate,:tenant,:workspace,:delivery,:terminal,:account,repeat('1',64),now(),
					        now()+interval '5 minutes',:issuer,'used-v55',repeat('2',64),'REPLACED',now())
					""", args));
			assertThat(admin.queryForList("SELECT id FROM logistics.delivery_handoff_token_record WHERE id=?",
					UUID.class, args.get("candidate"))).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_workspace_id',?,false)", other.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM logistics.buyer_receipt_fact", UUID.class))
					.containsExactly(other.get("receipt"));
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false)", UUID.randomUUID().toString());
			assertThat(scoped.queryForList("SELECT id FROM logistics.delivery_handoff_token", UUID.class)).isEmpty();
			assertThat(scoped.queryForList("SELECT id FROM logistics.buyer_receipt_fact", UUID.class)).isEmpty();
		}
	}

	private static void assertMigratedInventoryLot(String jdbcUrl, JdbcTemplate admin, Map<String, UUID> fixture,
			Map<String, UUID> other) throws Exception {
		UUID secondZone = UUID.randomUUID();
		admin.update("""
				INSERT INTO warehouse.storage_zone (id,tenant_id,workspace_id,warehouse_id,code,name,zone_type,created_at,updated_at)
				VALUES (?,?,?,?,'V54','Second zone','AMBIENT',now(),now())
				""", secondZone, fixture.get("tenant"), fixture.get("workspace"), fixture.get("warehouse"));
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD)) {
			JdbcTemplate scoped = new JdbcTemplate(new SingleConnectionDataSource(runtime, true));
			assertThat(scoped.queryForList("SELECT id FROM warehouse.inventory_lot", UUID.class)).isEmpty();
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false), set_config('app.current_workspace_id',?,false)",
					fixture.get("tenant").toString(), fixture.get("workspace").toString());
			assertThat(scoped.queryForList("SELECT id FROM warehouse.inventory_lot", UUID.class))
					.containsExactly(fixture.get("lot"));
			assertThat(scoped.queryForObject("SELECT reserved_quantity FROM warehouse.inventory_lot WHERE id=?",
					BigDecimal.class, fixture.get("lot"))).isEqualByComparingTo("2");
			String update = "UPDATE warehouse.inventory_lot SET stock_quantity=stock_quantity+3,version=version+1 "
					+ "WHERE id=? AND version=?";
			assertThat(scoped.update(update, fixture.get("lot"), 7)).isEqualTo(1);
			assertThat(scoped.update(update, fixture.get("lot"), 7)).isZero();
			assertThat(scoped.update(update, other.get("lot"), 0)).isZero();
			assertThat(scoped.queryForObject("SELECT stock_quantity FROM warehouse.inventory_lot WHERE id=?",
					BigDecimal.class, fixture.get("lot"))).isEqualByComparingTo("8");
			assertThat(admin.queryForObject("SELECT stock_quantity FROM warehouse.inventory_lot WHERE id=?",
					BigDecimal.class, other.get("lot"))).isEqualByComparingTo("13");

			String receive = """
					INSERT INTO warehouse.inventory_lot
					    (id,tenant_id,workspace_id,warehouse_id,zone_id,sku_id,catalog_item_id,batch_number,
					     expiration_date,received_at,stock_quantity,unit,status)
					VALUES (?,?,?,?,?,?,?,?,current_date+30,now(),7,'UNIT','AVAILABLE')
					""";
			UUID candidate = UUID.randomUUID();
			assertSqlState("23505", () -> scoped.update(receive, candidate, fixture.get("tenant"),
					fixture.get("workspace"), fixture.get("warehouse"), secondZone, fixture.get("sku"), "V54-other-item", "LOT-52"));
			assertSqlState("23505", () -> scoped.update(receive, candidate, fixture.get("tenant"),
					fixture.get("workspace"), fixture.get("warehouse"), secondZone, fixture.get("otherSku"), "V52-1", "LOT-52"));
			assertSqlState("23503", () -> scoped.update(receive, candidate, fixture.get("tenant"),
					fixture.get("workspace"), fixture.get("warehouse"), other.get("zone"), fixture.get("sku"), "V52-1", "LOT-V54"));
			assertSqlState("23503", () -> scoped.update(receive, candidate, fixture.get("tenant"),
					fixture.get("workspace"), fixture.get("warehouse"), secondZone, other.get("sku"), "V52-1", "LOT-V54"));
			assertThat(admin.queryForList("SELECT id FROM warehouse.inventory_lot_record WHERE id=?", UUID.class, candidate))
					.isEmpty();
			assertSqlState("23503", () -> scoped.update(
					"UPDATE warehouse.physical_allocation_line SET lot_id=? WHERE id=?", other.get("lot"), fixture.get("line")));
			assertSqlState("23514", () -> scoped.update(
					"UPDATE warehouse.inventory_lot SET zone_id=? WHERE id=?", secondZone, fixture.get("lot")));
			assertSqlState("23503", () -> scoped.update(
					"DELETE FROM warehouse.inventory_lot WHERE id=?", fixture.get("lot")));
			assertThat(scoped.update(receive, candidate, fixture.get("tenant"), fixture.get("workspace"),
					fixture.get("warehouse"), secondZone, fixture.get("sku"), "V52-1", "LOT-V54")).isEqualTo(1);
			scoped.queryForList("SELECT set_config('app.current_tenant_id',?,false)", UUID.randomUUID().toString());
			assertThat(scoped.queryForList("SELECT id FROM warehouse.inventory_lot", UUID.class)).isEmpty();
		}
	}

	private static void assertSqlState(String state, Runnable write) {
		assertThatThrownBy(write::run).rootCause().isInstanceOfSatisfying(java.sql.SQLException.class,
				error -> assertThat(error.getSQLState()).isEqualTo(state));
	}

	private static void assertUnexpectedColumnGrantsRejected() throws Exception {
		try (Connection admin = DriverManager.getConnection(
					DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
				Statement grants = admin.createStatement();
				Connection runtime = DriverManager.getConnection(
					DATABASE.getJdbcUrl(), "nexa_runtime", RUNTIME_PASSWORD);
				Connection writer = DriverManager.getConnection(
					DATABASE.getJdbcUrl(), "nexa_policy_snapshot_writer", POLICY_SNAPSHOT_WRITER_PASSWORD)) {
			ThrowingCallable verifyRuntime = () -> TenantBusinessDatabaseReadinessVerifier.verifyRuntimeRole(runtime);
			String runtimeMessage = "Tenant runtime or migrator role privileges are not least-privileged";
			assertColumnGrantRejected(grants, "UPDATE (database_identity) ON nexa_platform.tenant_business_database_identity",
					"nexa_runtime", verifyRuntime, runtimeMessage);
			assertColumnGrantRejected(grants, "REFERENCES (workspace_id) ON nexa_platform.tenant_workspace_scope_anchor",
					"nexa_runtime", verifyRuntime, runtimeMessage);
			assertColumnGrantRejected(grants, "INSERT (tenant_id) ON nexa_platform.purchase_request_expiry_policy_snapshot",
					"nexa_runtime", verifyRuntime, runtimeMessage);

			ThrowingCallable verifyWriter =
					() -> TenantBusinessDatabaseReadinessVerifier.verifyPolicySnapshotWriterRole(writer);
			String writerMessage = "Tenant policy-snapshot writer role privileges are not least-privileged";
			assertColumnGrantRejected(grants, "UPDATE (database_identity) ON nexa_platform.tenant_business_database_identity",
					"nexa_policy_snapshot_writer", verifyWriter, writerMessage);
			assertColumnGrantRejected(grants, "INSERT (workspace_id) ON nexa_platform.tenant_workspace_scope_anchor",
					"nexa_policy_snapshot_writer", verifyWriter, writerMessage);
			assertColumnGrantRejected(grants, "REFERENCES (workspace_id) ON nexa_platform.purchase_request_expiry_policy_snapshot",
					"nexa_policy_snapshot_writer", verifyWriter, writerMessage);
			assertColumnGrantRejected(grants, "SELECT (installed_rank) ON public.flyway_schema_history",
					"nexa_policy_snapshot_writer", verifyWriter, writerMessage);
		}
	}

	private static void assertColumnGrantRejected(Statement grants, String privilege, String role,
			ThrowingCallable verify, String message) throws Exception {
		grants.execute("GRANT " + privilege + " TO " + role);
		try {
			assertThatThrownBy(verify).isInstanceOf(IllegalStateException.class).hasMessage(message);
		} finally {
			grants.execute("REVOKE " + privilege + " FROM " + role);
		}
		assertThatCode(verify).doesNotThrowAnyException();
	}

	private static void migrateTenantDatabaseTo(String jdbcUrl, String version) {
		Flyway.configure()
				.dataSource(jdbcUrl, "nexa_migrator", MIGRATOR_PASSWORD)
				.locations("classpath:db/tenant-migration")
				.target(MigrationVersion.fromVersion(version))
				.cleanDisabled(true)
				.load()
				.migrate();
	}

	private static Map<String, UUID> seedLegacyDeliveryReturns(JdbcTemplate admin, UUID tenant, UUID workspace) {
		Map<String, UUID> ids = new HashMap<>(Map.of("tenant", tenant, "workspace", workspace));
		for (String key : Set.of("backing", "commitment", "allocation", "actor", "attempt", "sku", "otherSku",
				"category", "brand", "family", "image", "removedImage", "warehouse", "zone", "lot", "line", "receipt",
				"backingLine", "backingPosition", "allocationEvent")) {
			ids.put(key, UUID.randomUUID());
		}
		var sql = new NamedParameterJdbcTemplate(admin.getDataSource());
		sql.update("""
				INSERT INTO catalog_management.category (id,tenant_id,workspace_id,slug,name,status,created_at,updated_at)
				VALUES (:category,:tenant,:workspace,'v52-category','Fixture category','ACTIVE',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO catalog_management.brand (id,tenant_id,workspace_id,slug,name,status,created_at,updated_at)
				VALUES (:brand,:tenant,:workspace,'v52-brand','Fixture brand','ACTIVE',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO catalog_management.product_family
				    (id,tenant_id,workspace_id,family_code,name,description,category_id,brand_id,storage_family,created_at,updated_at)
				VALUES (:family,:tenant,:workspace,'V52','Fixture family','Fixture',:category,:brand,'AMBIENT',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO catalog_management.sellable_sku
				    (id,tenant_id,workspace_id,family_id,sku_code,presentation,packaging_type,unit_of_measure,created_at,updated_at)
				VALUES (:sku,:tenant,:workspace,:family,'V52-1','Fixture unit','UNIT','UNIT',now(),now()),
				       (:otherSku,:tenant,:workspace,:family,'V52-2','Fixture unit','UNIT','UNIT',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO catalog_management.product_family_image
				    (tenant_id,workspace_id,family_id,id,sort_order,content_type,alt_text,image_bytes,
				     command_key_sha256,request_sha256,removed_at)
				VALUES (:tenant,:workspace,:family,:image,1,'image/png','Fixture image',decode('89504e47','hex'),
				        repeat('a',64),repeat('b',64),null),
				       (:tenant,:workspace,:family,:removedImage,2,'image/png','Removed fixture image',null,
				        repeat('b',64),repeat('c',64),timestamptz '2026-01-01 00:00:00+00')
				""", ids);
		sql.update("""
				INSERT INTO warehouse.warehouse (id,tenant_id,workspace_id,code,name,created_at,updated_at)
				VALUES (:warehouse,:tenant,:workspace,'V52','Fixture warehouse',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO warehouse.storage_zone (id,tenant_id,workspace_id,warehouse_id,code,name,zone_type,created_at,updated_at)
				VALUES (:zone,:tenant,:workspace,:warehouse,'V52','Fixture zone','AMBIENT',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO warehouse.inventory_lot
				    (id,tenant_id,workspace_id,warehouse_id,zone_id,sku_id,catalog_item_id,batch_number,
				     expiration_date,received_at,stock_quantity,unit,status)
				VALUES (:lot,:tenant,:workspace,:warehouse,:zone,:sku,'V52-1','LOT-52',
				        current_date+30,now(),5,'UNIT','AVAILABLE')
				""", ids);
		sql.update("""
				INSERT INTO warehouse.inventory_backing
				    (id,tenant_id,workspace_id,commercial_commitment_id,status,requested_at,completed_at,updated_at)
				VALUES (:backing,:tenant,:workspace,:commitment,'CONSUMED',now(),now(),now())
				""", ids);
		sql.update("""
				INSERT INTO warehouse.inventory_backing_line
				    (id,tenant_id,workspace_id,backing_id,sku_id,catalog_item_id,requested_quantity,backed_quantity,unit,created_at)
				VALUES (:backingLine,:tenant,:workspace,:backing,:sku,'V52-1',5,5,'UNIT',now())
				""", ids);
		sql.update("""
				INSERT INTO warehouse.inventory_backing_position
				    (id,tenant_id,workspace_id,backing_line_id,warehouse_id,quantity,created_at)
				VALUES (:backingPosition,:tenant,:workspace,:backingLine,:warehouse,5,now())
				""", ids);
		sql.update("""
				INSERT INTO warehouse.physical_allocation
				    (id,tenant_id,workspace_id,sales_order_id,commercial_commitment_id,inventory_backing_id,
				     fulfillment_id,status,allocated_at,consumed_at,created_at,updated_at,actor_membership_id,idempotency_key,request_hash)
				VALUES (:allocation,:tenant,:workspace,gen_random_uuid(),:commitment,:backing,
				        gen_random_uuid(),'CONSUMED',now(),now(),now(),now(),:actor,'v52-fixture',repeat('a',64))
				""", ids);
		sql.update("""
				INSERT INTO warehouse.physical_allocation_event
				    (id,tenant_id,workspace_id,physical_allocation_id,event_type,actor_membership_id,reason,occurred_at)
				VALUES (:allocationEvent,:tenant,:workspace,:allocation,'CONSUMED',:actor,'Historical allocation event',now())
				""", ids);
		sql.update("""
				INSERT INTO warehouse.physical_allocation_line
				    (id,tenant_id,workspace_id,physical_allocation_id,sku_id,catalog_item_id,warehouse_id,zone_id,
				     lot_id,quantity,consumed_quantity,unit,expiration_date,created_at)
				VALUES (:line,:tenant,:workspace,:allocation,:sku,'V52-1',:warehouse,:zone,
				        :lot,5,5,'UNIT',current_date+30,now())
				""", ids);
		sql.update("""
				INSERT INTO warehouse.delivery_return_expectation
				    (tenant_id,workspace_id,attempt_id,sku_id,allocation_id,order_number,quantity)
				VALUES (:tenant,:workspace,:attempt,:sku,:allocation,'ORDER-52',2.25),
				       (:tenant,:workspace,:attempt,:otherSku,:allocation,'ORDER-52',3)
				""", ids);
		sql.update("""
				INSERT INTO warehouse.delivery_return_receipt
				    (id,tenant_id,workspace_id,attempt_id,sku_id,allocation_line_id,quantity,receive_reason,received_by)
				VALUES (:receipt,:tenant,:workspace,:attempt,:sku,:line,1.25,'Fixture inspection',:actor)
				""", ids);
		return ids;
	}

	private static void assertDeliveryReturnScope(String jdbcUrl, UUID tenant, UUID workspace,
			UUID otherWorkspace, Map<String, UUID> fixture, Map<String, UUID> otherFixture) throws Exception {
		try (Connection runtime = DriverManager.getConnection(jdbcUrl, "nexa_runtime", RUNTIME_PASSWORD);
				Statement sql = runtime.createStatement()) {
			assertReturnCounts(runtime, fixture.get("attempt"), 0, 0, 0);
			assertImageCount(runtime, fixture.get("family"), 0);
			sql.execute("SELECT set_config('app.current_tenant_id','" + tenant + "',false), "
					+ "set_config('app.current_workspace_id','" + otherWorkspace + "',false)");
			assertReturnCounts(runtime, fixture.get("attempt"), 0, 0, 0);
			assertReturnCounts(runtime, otherFixture.get("attempt"), 1, 2, 1);
			assertImageCount(runtime, otherFixture.get("family"), 2);
			assertImageCount(runtime, fixture.get("family"), 0);
			try (PreparedStatement insert = runtime.prepareStatement("""
					INSERT INTO catalog_management.product_family_image
					    (family_id,id,sort_order,content_type,alt_text,image_bytes,command_key_sha256,request_sha256)
					VALUES (?,gen_random_uuid(),3,'image/png','Foreign family',decode('89504e47','hex'),
					        repeat('d',64),repeat('e',64))
					""")) {
				insert.setObject(1, fixture.get("family"));
				assertThatThrownBy(insert::executeUpdate).isInstanceOfSatisfying(java.sql.SQLException.class,
						error -> assertThat(error.getSQLState()).isEqualTo("42501"));
			}
			try (PreparedStatement insert = runtime.prepareStatement("""
					INSERT INTO warehouse.delivery_return_expectation (attempt_id,sku_id,quantity) VALUES (?,?,1)
					""")) {
				insert.setObject(1, fixture.get("attempt"));
				insert.setObject(2, UUID.randomUUID());
				assertThatThrownBy(insert::executeUpdate).isInstanceOfSatisfying(java.sql.SQLException.class,
						error -> assertThat(error.getSQLState()).isEqualTo("42501"));
			}
			try (PreparedStatement insert = runtime.prepareStatement("""
					INSERT INTO warehouse.delivery_return_receipt
					    (id,tenant_id,workspace_id,attempt_id,sku_id,allocation_line_id,quantity,receive_reason,received_by)
					VALUES (gen_random_uuid(),?,?,?,?,?,1,'Fixture inspection',?)
					""")) {
				insert.setObject(1, tenant);
				insert.setObject(2, otherWorkspace);
				insert.setObject(3, fixture.get("attempt"));
				insert.setObject(4, fixture.get("sku"));
				insert.setObject(5, otherFixture.get("line"));
				insert.setObject(6, otherFixture.get("actor"));
				assertThatThrownBy(insert::executeUpdate).isInstanceOfSatisfying(java.sql.SQLException.class, error -> {
					assertThat(error.getSQLState()).isEqualTo("23503");
					assertThat(error.getMessage()).contains("delivery_return_receipt_attempt_scope_fk");
				});
			}
			sql.execute("SELECT set_config('app.current_workspace_id','" + workspace + "',false)");
			assertReturnCounts(runtime, fixture.get("attempt"), 1, 2, 1);
			assertReturnCounts(runtime, otherFixture.get("attempt"), 0, 0, 0);
			assertImageCount(runtime, fixture.get("family"), 2);
			assertImageCount(runtime, otherFixture.get("family"), 0);
			sql.execute("SELECT set_config('app.current_tenant_id','" + UUID.randomUUID() + "',false)");
			assertReturnCounts(runtime, fixture.get("attempt"), 0, 0, 0);
			assertImageCount(runtime, fixture.get("family"), 0);
		}
	}

	private static void assertImageCount(Connection runtime, UUID family, int count) throws Exception {
		try (PreparedStatement sql = runtime.prepareStatement("""
				SELECT count(*) FROM catalog_management.product_family_image WHERE family_id=?
				""")) {
			sql.setObject(1, family);
			try (var result = sql.executeQuery()) {
				assertThat(result.next()).isTrue();
				assertThat(result.getInt(1)).isEqualTo(count);
			}
		}
	}

	private static void assertReturnCounts(Connection runtime, UUID attempt, int attempts, int expectations,
			int receipts) throws Exception {
		try (PreparedStatement sql = runtime.prepareStatement("""
				SELECT (SELECT count(*) FROM warehouse.delivery_return_attempt WHERE attempt_id=?),
				       (SELECT count(*) FROM warehouse.delivery_return_expectation WHERE attempt_id=?),
				       (SELECT count(*) FROM warehouse.delivery_return_receipt WHERE attempt_id=?)
				""")) {
			for (int index = 1; index <= 3; index++) sql.setObject(index, attempt);
			try (var result = sql.executeQuery()) {
				assertThat(result.next()).isTrue();
				assertThat(result.getInt(1)).isEqualTo(attempts);
				assertThat(result.getInt(2)).isEqualTo(expectations);
				assertThat(result.getInt(3)).isEqualTo(receipts);
			}
		}
	}

	private static void seedLegacyIndividualBuyer(UUID tenantId, UUID workspaceId,
			UUID clientAccountId, UUID buyerMembershipId) throws Exception {
		try (Connection connection = DriverManager.getConnection(
				DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
			PreparedStatement account = connection.prepareStatement("""
				INSERT INTO sales.client_account (
					id,tenant_id,workspace_id,code,business_name,commercial_name,segment,
					contact_person,contact_email,phone,delivery_profile,payment_condition,status,
					created_at,updated_at,account_type
				) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'INDIVIDUAL')
				""");
			PreparedStatement membership = connection.prepareStatement("""
				INSERT INTO sales.client_account_membership (
					client_account_id,workspace_membership_id,tenant_id,workspace_id,created_at
				) VALUES (?,?,?,?,TIMESTAMPTZ '2025-01-02 03:04:05+00')
				""")) {
			account.setObject(1, clientAccountId);
			account.setObject(2, tenantId);
			account.setObject(3, workspaceId);
			account.setString(4, "MIG-" + clientAccountId.toString().substring(0, 12));
			account.setString(5, "Synthetic individual account");
			account.setString(6, "Synthetic account");
			account.setString(7, "TEST");
			account.setString(8, "Test Buyer");
			account.setString(9, "buyer@example.invalid");
			account.setString(10, "+51000000000");
			account.setString(11, "{}");
			account.setString(12, "prepaid");
			account.setString(13, "ACTIVE");
			account.setObject(14, java.time.OffsetDateTime.parse("2025-01-02T03:04:05Z"));
			account.setObject(15, java.time.OffsetDateTime.parse("2025-01-02T03:04:05Z"));
			account.executeUpdate();
			membership.setObject(1, clientAccountId);
			membership.setObject(2, buyerMembershipId);
			membership.setObject(3, tenantId);
			membership.setObject(4, workspaceId);
			membership.executeUpdate();
		}
	}

	private static void assertLegacyMembershipBackfills(UUID firstAccountId, UUID secondAccountId)
			throws Exception {
		try (Connection connection = DriverManager.getConnection(
				DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
			PreparedStatement statement = connection.prepareStatement("""
				SELECT count(*)
				  FROM sales.client_account_membership member
			  JOIN sales.client_account account
			    ON account.tenant_id=member.tenant_id
			   AND account.workspace_id=member.workspace_id
			   AND account.id=member.client_account_id
			 WHERE member.client_account_id IN (?,?)
			   AND member.updated_at=member.created_at
			   AND member.individual_account_id=member.client_account_id
			""")) {
			statement.setObject(1, firstAccountId);
			statement.setObject(2, secondAccountId);
			try (var result = statement.executeQuery()) {
				assertThat(result.next()).isTrue();
				assertThat(result.getInt(1)).isEqualTo(2);
			}
		}
	}

	private static void assertRoleInheritanceRejected(Path tenantDirectory, UUID tenantId, UUID workspaceId,
			UUID databaseIdentity, String credentialReference, String roleName) throws Exception {
		try (Connection admin = DriverManager.getConnection(
				DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
			Statement statement = admin.createStatement()) {
			statement.execute("ALTER ROLE " + roleName + " INHERIT");
		}
		try {
			assertThatThrownBy(() -> LocalTenantBusinessDatabaseProvisioningCli.verify(
					tenantDirectory, tenantId, workspaceId, databaseIdentity, credentialReference))
					.isInstanceOf(IllegalStateException.class)
					.hasMessage("Tenant runtime or migrator role privileges are not least-privileged");
		} finally {
			try (Connection admin = DriverManager.getConnection(
					DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
				Statement statement = admin.createStatement()) {
				statement.execute("ALTER ROLE " + roleName + " NOINHERIT");
			}
		}
	}

	private static void seedIdentityAndScope(UUID tenantId, UUID workspaceId, UUID databaseIdentity) throws Exception {
		try (Connection connection = DriverManager.getConnection(
				DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
			PreparedStatement identity = connection.prepareStatement("""
				INSERT INTO nexa_platform.tenant_business_database_identity(singleton, tenant_id, database_identity)
				VALUES (TRUE, ?, ?)
				""");
			PreparedStatement anchor = connection.prepareStatement("""
				INSERT INTO nexa_platform.tenant_workspace_scope_anchor(tenant_id, workspace_id)
				VALUES (?, ?)
				""")) {
			identity.setObject(1, tenantId);
			identity.setObject(2, databaseIdentity);
			identity.executeUpdate();
			anchor.setObject(1, tenantId);
			anchor.setObject(2, workspaceId);
			anchor.executeUpdate();
		}
	}

	private static void seedWorkspaceScope(UUID tenantId, UUID workspaceId) throws Exception {
		try (Connection connection = DriverManager.getConnection(
				DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
			PreparedStatement anchor = connection.prepareStatement("""
				INSERT INTO nexa_platform.tenant_workspace_scope_anchor(tenant_id, workspace_id)
				VALUES (?, ?)
				""")) {
			anchor.setObject(1, tenantId);
			anchor.setObject(2, workspaceId);
			anchor.executeUpdate();
		}
	}

	private static void writePrivateFile(Path path, String content) throws Exception {
		Files.writeString(path, content);
		Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
	}

	private static Set<PosixFilePermission> privateDirectoryPermissions() {
		return Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
				PosixFilePermission.OWNER_EXECUTE);
	}
}
