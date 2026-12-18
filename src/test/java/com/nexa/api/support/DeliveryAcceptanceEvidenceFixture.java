package com.nexa.api.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Synthetic delivery evidence shared by migration and routing tests. */
public final class DeliveryAcceptanceEvidenceFixture {
	private DeliveryAcceptanceEvidenceFixture() { }

	public static Map<String, UUID> seed(JdbcTemplate admin, UUID tenant, UUID workspace,
			UUID account, UUID buyer) {
		Map<String, UUID> ids = new HashMap<>(Map.of("tenant", tenant, "workspace", workspace,
				"account", account, "buyer", buyer));
		for (String key : Set.of("order", "reservation", "dispatch", "delivery", "activeOrder", "activeReservation",
				"activeDispatch", "activeDelivery", "active", "terminal",
				"issuer", "activeToken", "usedToken", "receipt", "pod")) {
			ids.put(key, UUID.randomUUID());
		}
		var sql = new NamedParameterJdbcTemplate(admin.getDataSource());
		sql.update("""
				INSERT INTO sales.sales_order
				    (id,tenant_id,workspace_id,number,client_account_id,created_by_membership_id,priority,currency,
				     total_amount,status,created_at,updated_at,order_source,origin_type)
				VALUES (:order,:tenant,:workspace,'SO-55',:account,:issuer,'NORMAL','PEN',20,'CONFIRMED',now(),now(),'MANUAL','MANUAL'),
				       (:activeOrder,:tenant,:workspace,'SO-55-A',:account,:issuer,'NORMAL','PEN',20,'CONFIRMED',now(),now(),'MANUAL','MANUAL')
				""", ids);
		sql.update("""
				INSERT INTO warehouse.inventory_reservation
				    (id,tenant_id,workspace_id,sales_order_id,order_number,client_account_id,status,created_at,updated_at,expires_at)
				VALUES (:reservation,:tenant,:workspace,:order,'SO-55',:account,'CONSUMED',now(),now(),now()+interval '1 day'),
				       (:activeReservation,:tenant,:workspace,:activeOrder,'SO-55-A',:account,'CONSUMED',now(),now(),now()+interval '1 day')
				""", ids);
		sql.update("""
				INSERT INTO logistics.dispatch_order
				    (id,tenant_id,workspace_id,dispatch_number,inventory_reservation_id,sales_order_id,
				     client_account_id,status,created_at,updated_at)
				VALUES (:dispatch,:tenant,:workspace,'DSP-55',:reservation,:order,:account,'DELIVERED',now(),now()),
				       (:activeDispatch,:tenant,:workspace,'DSP-55-A',:activeReservation,:activeOrder,:account,'IN_ROUTE',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO logistics.delivery
				    (id,tenant_id,workspace_id,dispatch_order_id,status,created_at,updated_at)
				VALUES (:delivery,:tenant,:workspace,:dispatch,'DELIVERED',now(),now()),
				       (:activeDelivery,:tenant,:workspace,:activeDispatch,'IN_TRANSIT',now(),now())
				""", ids);
		sql.update("""
				INSERT INTO logistics.delivery_attempt
				    (id,tenant_id,workspace_id,delivery_id,attempt_number,status,occurred_at,created_at,outcome,attempted_at)
				VALUES (:terminal,:tenant,:workspace,:delivery,1,'FINAL',now(),now(),'DELIVERED',now())
				""", ids);
		sql.update("""
				INSERT INTO logistics.delivery_active_attempt
				    (id,tenant_id,workspace_id,delivery_id,attempt_number,started_by_membership_id,started_at,idempotency_key,request_hash)
				VALUES (:active,:tenant,:workspace,:activeDelivery,1,:issuer,now(),'start-v55',repeat('b',64))
				""", ids);
		sql.update("""
				INSERT INTO logistics.delivery_handoff_token
				    (id,tenant_id,workspace_id,delivery_id,delivery_attempt_id,delivery_active_attempt_id,customer_account_id,
				     token_hash,issued_at,expires_at,issuer_membership_id,idempotency_key,request_hash,status,created_at)
				VALUES (:usedToken,:tenant,:workspace,:delivery,:terminal,null,:account,repeat('c',64),
				        now(),now()+interval '5 minutes',:issuer,'used-v55',repeat('d',64),'CONSUMED',now()),
				       (:activeToken,:tenant,:workspace,:activeDelivery,null,:active,:account,repeat('e',64),
				        now(),now()+interval '5 minutes',:issuer,'active-v55',repeat('f',64),'ACTIVE',now())
				""", ids);
		sql.update("""
				INSERT INTO logistics.buyer_receipt_fact
				    (id,tenant_id,workspace_id,delivery_id,delivery_attempt_id,customer_account_id,buyer_membership_id,
				     handoff_token_id,decision,driver_delivered_quantity,accepted_quantity,occurred_at,idempotency_key,request_hash)
				VALUES (:receipt,:tenant,:workspace,:delivery,:terminal,:account,:buyer,:usedToken,'ACCEPTED',
				        1.2500,1.2500,now(),'receipt-v55',repeat('a',64))
				""", ids);
		sql.update("""
				INSERT INTO logistics.proof_of_delivery
				    (id,tenant_id,workspace_id,dispatch_order_id,delivery_id,attempt_id,completed_at,status,created_at,
				     sealed_at,buyer_membership_id,buyer_receipt_fact_id)
				VALUES (:pod,:tenant,:workspace,:dispatch,:delivery,:terminal,now(),'SEALED',now(),now(),:buyer,:receipt)
				""", ids);
		return ids;
	}

	public static Map<String, UUID> seedWithBuyer(JdbcTemplate admin, UUID tenant, UUID workspace) {
		UUID account = UUID.randomUUID();
		UUID buyer = UUID.randomUUID();
		admin.update("""
				INSERT INTO sales.client_account
				    (id,tenant_id,workspace_id,code,business_name,commercial_name,segment,contact_person,
				     contact_email,phone,delivery_profile,payment_condition,status,created_at,updated_at,account_type)
				VALUES (?,?,?,'EVIDENCE-55','Evidence fixture','Evidence fixture','TEST','Fixture',
				        'buyer@example.invalid','+51000000000','STANDARD','IMMEDIATE','ACTIVE',now(),now(),'INDIVIDUAL')
				""", account, tenant, workspace);
		admin.update("""
				INSERT INTO sales.client_account_membership
				    (client_account_id,workspace_membership_id,tenant_id,workspace_id,created_at)
				VALUES (?,?,?,?,now())
				""", account, buyer, tenant, workspace);
		return seed(admin, tenant, workspace, account, buyer);
	}
}
