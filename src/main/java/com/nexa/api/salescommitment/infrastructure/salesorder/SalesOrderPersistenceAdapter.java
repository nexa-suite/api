package com.nexa.api.salescommitment.infrastructure.salesorder;

import com.nexa.api.salescommitment.application.exception.PurchaseRequestTransitionException;
import com.nexa.api.salescommitment.application.exception.SalesConcurrencyConflictException;
import com.nexa.api.salescommitment.application.exception.SalesResourceNotFoundException;
import com.nexa.api.salescommitment.application.exception.SalesIdempotencyPayloadConflictException;
import com.nexa.api.salescommitment.application.exception.CommercialBusinessException;
import com.nexa.api.salescommitment.application.exception.PurchaseRequestExpiredException;
import com.nexa.api.salescommitment.application.model.SalesPage;
import com.nexa.api.salescommitment.application.salesorder.model.FulfillmentCandidateView;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderEventView;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderFilter;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderSalesOwnerScope;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderLineView;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderView;
import com.nexa.api.salescommitment.application.salesorder.port.SalesOrderPersistencePort;
import com.nexa.api.salescommitment.application.publicapi.SalesOrderFinancialStateQuery;
import com.nexa.api.salescommitment.application.salesorder.port.SalesOrderAggregatePersistencePort;
import com.nexa.api.salescommitment.application.salesorder.port.SalesOrderConversionPersistencePort;
import com.nexa.api.salescommitment.application.port.CommercialCommitmentPort;
import com.nexa.api.customerbuyerrelationships.contract.CustomerAccountId;
import com.nexa.api.customerbuyerrelationships.application.publicapi.CustomerAccountQuery;
import com.nexa.api.payments.application.publicapi.PaymentConfirmationQuery;
import com.nexa.api.payments.application.publicapi.BuyerWalletReservationCommands;
import com.nexa.api.payments.application.publicapi.BuyerWalletReservationCommands.ApprovedPurchaseRequestReserveCommand;
import com.nexa.api.payments.application.publicapi.BuyerWalletReservationCommands.ReserveCommand;
import com.nexa.api.payments.application.publicapi.BuyerWalletReservationCommands.TransitionCommand;
import com.nexa.api.creditreceivables.application.publicapi.FinancialAdjustmentCommands;
import com.nexa.api.creditreceivables.application.publicapi.ReceivableCommands;
import com.nexa.api.salescommitment.domain.model.purchaserequest.BuyerMembershipId;
import com.nexa.api.salescommitment.domain.model.purchaserequest.PurchaseRequestId;
import com.nexa.api.salescommitment.domain.model.salesorder.ApprovedPurchaseRequestSnapshot;
import com.nexa.api.salescommitment.domain.model.salesorder.SalesOrder;
import com.nexa.api.salescommitment.domain.model.salesorder.SalesOrderId;
import com.nexa.api.salescommitment.domain.model.salesorder.SalesOrderLine;
import com.nexa.api.salescommitment.domain.model.salesorder.SalesOrderNumber;
import com.nexa.api.salescommitment.domain.model.salesorder.SalesOrderStatus;
import com.nexa.api.salescommitment.domain.model.purchaserequest.PaymentOption;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.Surface;
import com.nexa.api.salescommitment.domain.model.purchaserequest.PurchaseRequestPriority;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.TenantId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.WorkspaceId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.shared.application.port.out.ChangeEventPersistencePort;
import com.nexa.api.shared.application.port.out.CanonicalOutboxPort;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.Clock;
import java.time.Year;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

@Repository
@Profile("!test")
public class SalesOrderPersistenceAdapter implements SalesOrderPersistencePort, SalesOrderAggregatePersistencePort,
		SalesOrderConversionPersistencePort, SalesOrderFinancialStateQuery {
	private final JdbcTemplate jdbc;
	private final CanonicalOutboxPort canonicalOutbox;
	private final ChangeEventPersistencePort changeFeed;
	private final CommercialCommitmentPort commitments;
	private final CustomerAccountQuery customers;
	private final PaymentConfirmationQuery paymentConfirmations;
	private final ReceivableCommands receivables;
	private final FinancialAdjustmentCommands financialAdjustments;
	private final Clock clock;
	private final ObjectMapper objectMapper;
	private final BuyerWalletReservationCommands walletReservations;

	@org.springframework.beans.factory.annotation.Autowired
	public SalesOrderPersistenceAdapter(JdbcTemplate jdbc, ChangeEventPersistencePort changeFeed,
			CommercialCommitmentPort commitments, CustomerAccountQuery customers, PaymentConfirmationQuery paymentConfirmations,
			ReceivableCommands receivables, FinancialAdjustmentCommands financialAdjustments, Clock clock, ObjectMapper objectMapper,
			CanonicalOutboxPort canonicalOutbox) {
		this(jdbc, changeFeed, commitments, customers, paymentConfirmations, receivables,
				financialAdjustments, clock, objectMapper, canonicalOutbox, null);
	}

	public SalesOrderPersistenceAdapter(JdbcTemplate jdbc, ChangeEventPersistencePort changeFeed,
			CommercialCommitmentPort commitments, CustomerAccountQuery customers, PaymentConfirmationQuery paymentConfirmations,
			ReceivableCommands receivables, FinancialAdjustmentCommands financialAdjustments, Clock clock, ObjectMapper objectMapper,
			CanonicalOutboxPort canonicalOutbox, BuyerWalletReservationCommands walletReservations) {
		this.jdbc = jdbc;
		this.canonicalOutbox = canonicalOutbox;
		this.changeFeed = changeFeed;
		this.commitments = commitments;
		this.customers = customers;
		this.paymentConfirmations = paymentConfirmations;
		this.receivables = receivables;
		this.financialAdjustments = financialAdjustments;
		this.clock = clock == null ? Clock.systemUTC() : clock;
		this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
		this.walletReservations = walletReservations;
	}

	public SalesOrderPersistenceAdapter(JdbcTemplate jdbc, ChangeEventPersistencePort changeFeed,
			CommercialCommitmentPort commitments, CustomerAccountQuery customers, PaymentConfirmationQuery paymentConfirmations,
			ReceivableCommands receivables, Clock clock, CanonicalOutboxPort canonicalOutbox) {
		this(jdbc, changeFeed, commitments, customers, paymentConfirmations, receivables, null, clock, new ObjectMapper(), canonicalOutbox);
	}

	public SalesOrderPersistenceAdapter(JdbcTemplate jdbc, ChangeEventPersistencePort changeFeed,
			CommercialCommitmentPort commitments, CustomerAccountQuery customers, PaymentConfirmationQuery paymentConfirmations,
			Clock clock, CanonicalOutboxPort canonicalOutbox) {
		this(jdbc, changeFeed, commitments, customers, paymentConfirmations, null, clock, canonicalOutbox);
	}

	public SalesOrderPersistenceAdapter(JdbcTemplate jdbc, ChangeEventPersistencePort changeFeed,
			CommercialCommitmentPort commitments, CustomerAccountQuery customers, CanonicalOutboxPort canonicalOutbox) {
		this(jdbc, changeFeed, commitments, customers, null, null, Clock.systemUTC(), canonicalOutbox);
	}

	public SalesOrderPersistenceAdapter(JdbcTemplate jdbc, ChangeEventPersistencePort changeFeed,
			CommercialCommitmentPort commitments, CustomerAccountQuery customers, Clock clock,
			CanonicalOutboxPort canonicalOutbox) {
		this(jdbc, changeFeed, commitments, customers, null, null, clock, canonicalOutbox);
	}

	@Override
	public Optional<SalesOrder> findForUpdate(String tenantId, String workspaceId, String salesOrderId) {
		List<Object> args = new ArrayList<>(List.of(uuid(tenantId), uuid(workspaceId), uuid(salesOrderId)));
		return jdbc.query(orderSql() + " where o.tenant_id=? and o.workspace_id=? and o.id=? for update of o", rs -> rs.next() ? Optional.of(aggregate(detail(rs))) : Optional.empty(), args.toArray());
	}

	@Override
	public Optional<SalesOrderFinancialStateQuery.State> findWalletRefundState(UUID tenantId, UUID workspaceId,
			UUID salesOrderId) {
		return jdbc.query("select status,payment_option from sales.sales_order "
				+ "where tenant_id=? and workspace_id=? and id=? for update",
			(rs, ignored) -> new SalesOrderFinancialStateQuery.State(rs.getString("status"),
					rs.getString("payment_option")), tenantId, workspaceId, salesOrderId).stream().findFirst();
	}

	@Override
	public SalesOrderFinancialStateQuery.CandidatePage findCancelledWalletRefundCandidates(UUID tenantId,
			UUID workspaceId, int page, int size) {
		long total = jdbc.queryForObject("select count(*) from sales.sales_order where tenant_id=? and workspace_id=? "
				+ "and status='CANCELLED' and payment_option='WALLET'", Long.class, tenantId, workspaceId);
		long offset = (long) Math.max(0, page) * Math.max(1, size);
		List<SalesOrderFinancialStateQuery.Candidate> items = jdbc.query(
				"select id,order_number from sales.sales_order where tenant_id=? and workspace_id=? "
						+ "and status='CANCELLED' and payment_option='WALLET' "
						+ "order by cancelled_at desc nulls last,order_number desc limit ? offset ?",
				(rs, ignored) -> new SalesOrderFinancialStateQuery.Candidate(
						rs.getObject("id", UUID.class), rs.getString("order_number")),
				tenantId, workspaceId, size, offset);
		return new SalesOrderFinancialStateQuery.CandidatePage(items, page, size, total);
	}

	@Override
    public SalesOrderView saveTransition(SalesOrder aggregate, String action, String reason, String actorMembershipId,
            String actorIdentityId, long expectedVersion, long nowEpochMillis) {
		return saveTransition(aggregate, action, reason, actorMembershipId, actorIdentityId,
			expectedVersion, nowEpochMillis, null);
	}

	@Override
	public SalesOrderView saveTransition(SalesOrder aggregate, String action, String reason, String actorMembershipId,
			String actorIdentityId, long expectedVersion, long nowEpochMillis, CurrentAccessContext actorContext) {
		if (aggregate.version() != expectedVersion) throw new SalesConcurrencyConflictException();
		UUID orderId = uuid(aggregate.id().value()), tenant = aggregate.tenantId().value(), workspace = aggregate.workspaceId().value(), actor = uuid(actorMembershipId);
		var current = jdbc.queryForObject(
				"select status,origin_type,commercial_commitment_id from sales.sales_order "
						+ "where tenant_id=? and workspace_id=? and id=? for update",
				(rs, row) -> new TransitionOrigin(rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class)),
				tenant, workspace, orderId);
		boolean directCommitment = "DIRECT_ORDER".equals(current.origin()) || "MANUAL".equals(current.origin());
		if ("confirm".equals(action) && directCommitment && (current.commitment() == null || commitments == null)) {
			throw new CommercialBusinessException("SALES_ORDER_TRANSITION_INVALID");
		}
		if ("confirm".equals(action) && aggregate.paymentOption() == PaymentOption.PREPAID
				&& (paymentConfirmations == null || !paymentConfirmations.isConfirmed(tenant, workspace, orderId))) {
			throw new CommercialBusinessException("PAYMENT_REQUIRED");
		}
		int changed = jdbc.update("update sales.sales_order set status=?,rejection_reason=?,confirmed_at=?,rejected_at=?,cancelled_at=?,updated_at=?,version=version+1 where tenant_id=? and workspace_id=? and id=? and status=? and version=?",
				aggregate.status().name(), aggregate.rejectionReason(), aggregate.confirmedAt() == null ? null : timestamp(aggregate.confirmedAt()), aggregate.rejectedAt() == null ? null : timestamp(aggregate.rejectedAt()), aggregate.cancelledAt() == null ? null : timestamp(aggregate.cancelledAt()), timestamp(nowEpochMillis), tenant, workspace, orderId, current.status(), expectedVersion);
		if (changed != 1) throw new SalesConcurrencyConflictException();
		if (aggregate.paymentOption() == PaymentOption.WALLET) {
			BuyerWalletReservationCommands wallet = requireWalletReservations(actorContext);
			TransitionCommand command = new TransitionCommand(orderId,
					walletTransitionIdempotencyKey(action, orderId), Instant.ofEpochMilli(nowEpochMillis));
			if ("confirm".equals(action)) wallet.consumeForSalesOrder(actorContext, command);
			else if ("cancel".equals(action) || "reject".equals(action)) wallet.releaseForSalesOrder(actorContext, command);
		}
		if ("confirm".equals(action) && aggregate.paymentOption() == PaymentOption.CREDIT_LINE) {
			if (receivables == null) throw new IllegalStateException("Tenant receivable command is not configured");
			receivables.postForCreditSalesOrder(tenant, workspace, orderId, uuid(aggregate.clientAccountId().value()),
					aggregate.totalSnapshot(), aggregate.currency(), Instant.ofEpochMilli(nowEpochMillis));
		}
		if (directCommitment && "confirm".equals(action)) {
			commitments.confirmDirectOrder(tenant, workspace, current.commitment(), orderId);
		} else if (current.commitment() != null && ("cancel".equals(action) || "reject".equals(action))) {
			if (commitments == null) throw new IllegalStateException("Commercial commitment is not configured");
			commitments.releaseForSalesOrder(tenant, workspace, orderId, "SALES_ORDER_" + aggregate.status().name());
		}
		if ("cancel".equals(action)) {
			if (paymentConfirmations == null) throw new IllegalStateException("Payment confirmation is not configured");
			var state = paymentConfirmations.claimForCancellation(tenant, workspace, orderId);
			if (state == PaymentConfirmationQuery.CancellationState.IN_PROGRESS) {
				throw new CommercialBusinessException("SALES_ORDER_PAYMENT_PENDING");
			}
			if (state == PaymentConfirmationQuery.CancellationState.UNPAID || state == PaymentConfirmationQuery.CancellationState.PAID) {
				boolean unpaid = state == PaymentConfirmationQuery.CancellationState.UNPAID;
				if (financialAdjustments == null) throw new IllegalStateException("Financial adjustment boundary is not configured");
				String adjustmentReason = reason == null || reason.isBlank()
						? "Sales order cancelled" : reason.trim();
				String idempotencyKey = "sales-order-cancellation-" + orderId;
				financialAdjustments.post(new FinancialAdjustmentCommands.Request(
						tenant, workspace, actor, uuid(actorIdentityId), null, orderId, null, orderId,
						"DECREASE", "DECREASE", aggregate.totalSnapshot(), aggregate.currency(), adjustmentReason,
						unpaid ? "UNPAID_ORDER_CANCELLATION" : "SALES_ORDER_CANCELLATION", idempotencyKey,
						sha256(idempotencyKey + "|" + aggregate.totalSnapshot().stripTrailingZeros().toPlainString()
								+ "|" + aggregate.currency() + "|" + adjustmentReason), "CUSTOMER_CREDIT", null,
						Instant.ofEpochMilli(nowEpochMillis)));
			}
		}
		jdbc.update("insert into sales.sales_order_event (id,sales_order_id,tenant_id,workspace_id,actor_membership_id,event_type,from_status,to_status,reason,occurred_at) values (?,?,?,?,?,'ORDER_STATUS_CHANGED',?,?,?,?)",
				UUID.randomUUID(), orderId, tenant, workspace, actor, current.status(), aggregate.status().name(), reason, timestamp(nowEpochMillis));
		String eventType = switch (action) {
			case "confirm" -> "sales.sales-order.confirmed";
			case "reject" -> "sales.sales-order.rejected";
			case "cancel" -> "sales.sales-order.cancelled";
			default -> throw new com.nexa.api.salescommitment.application.exception.SalesOrderTransitionException();
		};
		changeFeed.append(tenant.toString(), workspace.toString(), aggregate.clientAccountId().toString(), "sales_order", orderId.toString(), eventType, aggregate.status().name(), nowEpochMillis, true);
		SalesOrderView result = find(tenant.toString(), workspace.toString(), null, orderId.toString()).orElseThrow();
		if ("confirm".equals(action)) {
			canonicalOutbox.append("SALES_ORDER_CONFIRMED", "SalesOrder", orderId, tenant, workspace,
					Instant.ofEpochMilli(nowEpochMillis), "sales-order-" + orderId, null, "1.0",
					Map.of("salesOrderId", orderId, "salesOrderVersion", result.version(), "status", result.status()));
		}
		return result;
	}

	@Override
	public Optional<SalesOrderView> findByIdempotency(String tenantId, String workspaceId, String actorMembershipId, String idempotencyKey) {
		lockConversionIdempotency(tenantId, workspaceId, actorMembershipId, idempotencyKey);
		return findIdempotent(tenantId, workspaceId, actorMembershipId, idempotencyKey);
	}

	@Override
	public Optional<SalesOrderView> findByIdempotency(String tenantId, String workspaceId, String actorMembershipId,
			String idempotencyKey, String requestHash) {
		lockConversionIdempotency(tenantId, workspaceId, actorMembershipId, idempotencyKey);
		return jdbc.query("select record.resource_id,record.request_hash,coalesce(response.response_json,record.response_json) "
				+ "from sales.idempotency_record record left join sales.idempotency_response response "
				+ "on response.tenant_id=record.tenant_id and response.workspace_id=record.workspace_id "
				+ "and response.actor_membership_id=record.actor_membership_id and response.operation=record.operation "
				+ "and response.idempotency_key=record.idempotency_key "
				+ "where record.tenant_id=? and record.workspace_id=? and record.actor_membership_id=? and record.operation='purchase-request-order-conversion' and record.idempotency_key=?",
			rs -> {
				if (!rs.next()) return Optional.empty();
				String stored = rs.getString(2);
				if (stored != null && !stored.isBlank() && !stored.equalsIgnoreCase(requestHash)) {
					throw new SalesIdempotencyPayloadConflictException();
				}
				return replaySnapshot(rs.getString(3), tenantId, workspaceId, rs.getObject(1).toString());
			}, uuid(tenantId), uuid(workspaceId), uuid(actorMembershipId), idempotencyKey);
	}

	@Override
	public Optional<ApprovedPurchaseRequestSnapshot> loadApprovedSnapshot(String tenantId, String workspaceId,
			String purchaseRequestId, long expectedVersion) {
		return loadApprovedSnapshot(tenantId, workspaceId, purchaseRequestId, expectedVersion, false);
	}

	@Override
	public Optional<ApprovedPurchaseRequestSnapshot> loadApprovedSnapshotForSystemWorkflow(String tenantId,
			String workspaceId, String purchaseRequestId, long expectedVersion) {
		return loadApprovedSnapshot(tenantId, workspaceId, purchaseRequestId, expectedVersion, true);
	}

	private Optional<ApprovedPurchaseRequestSnapshot> loadApprovedSnapshot(String tenantId, String workspaceId,
			String purchaseRequestId, long expectedVersion, boolean systemWorkflow) {
		UUID tenant = uuid(tenantId), workspace = uuid(workspaceId), request = uuid(purchaseRequestId);
		PurchaseRequestRow pr = jdbc.query("select client_account_id,buyer_membership_id,status,version,priority,requested_delivery_date,delivery_profile_snapshot,payment_option,comments,expires_at from sales.purchase_request where tenant_id=? and workspace_id=? and id=? for update",
				rs -> rs.next() ? new PurchaseRequestRow(rs.getObject(1).toString(), rs.getObject(2).toString(), rs.getString(3), rs.getLong(4), rs.getString(5), rs.getObject(6, java.time.LocalDate.class), rs.getString(7), rs.getString(8), rs.getString(9), rs.getTimestamp(10) == null ? null : rs.getTimestamp(10).toInstant()) : null,
				tenant, workspace, request);
		if (pr == null) throw new SalesResourceNotFoundException("purchase-request");
		if ("CONVERTED".equals(pr.status()) || "CONVERTED_TO_ORDER".equals(pr.status())) return Optional.empty();
		if ("EXPIRED".equals(pr.status()) || (pr.expiresAt() != null && !clock.instant().isBefore(pr.expiresAt()))) {
            if (!"EXPIRED".equals(pr.status())) {
				int expired = jdbc.update("update sales.purchase_request set status='EXPIRED',review_note=?,updated_at=?,version=version+1 where tenant_id=? and workspace_id=? and id=? and status in ('SUBMITTED','CHANGES_PROPOSED','IN_REVIEW','APPROVED') and version=?",
                        "Business expiry", Timestamp.from(clock.instant()), tenant, workspace, request, pr.version());
                if (expired == 1) commitments.releaseForPurchaseRequest(tenant, workspace, request, "EXPIRED");
            } else {
                commitments.releaseForPurchaseRequest(tenant, workspace, request, "EXPIRED");
            }
			throw new PurchaseRequestExpiredException();
		}
		boolean statusAllowed = systemWorkflow
				? "APPROVED".equals(pr.status())
				: "SUBMITTED".equals(pr.status()) || "IN_REVIEW".equals(pr.status()) || "APPROVED".equals(pr.status());
		if (!statusAllowed
				|| pr.version() != expectedVersion) throw new SalesConcurrencyConflictException();
		List<PurchaseRequestLineRow> requestLines = jdbc.query("select catalog_item_id,item_name_snapshot,presentation_snapshot,quantity,unit,unit_price_amount,unit_price_currency,sku_id,product_family_id,sku_code_snapshot,product_family_code_snapshot from sales.purchase_request_line where purchase_request_id=? and superseded_at is null order by created_at,id",
				(rs, row) -> new PurchaseRequestLineRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4), rs.getString(5), rs.getBigDecimal(6), rs.getString(7), rs.getObject(8, UUID.class), rs.getObject(9, UUID.class), rs.getString(10), rs.getString(11)), request);
		if (requestLines.isEmpty()) throw new PurchaseRequestTransitionException();
		String currency = requestLines.getFirst().currency();
		List<SalesOrderLine> lines = requestLines.stream().map(line -> new SalesOrderLine(line.catalogItemId(), line.itemName(), line.presentation(), line.quantity(), line.unit(), line.price(), line.currency(), line.quantity().multiply(line.price()), line.skuId(), line.familyId(), line.skuCode(), line.familyCode())).toList();
		BigDecimal total = lines.stream().map(line -> line.quantity().multiply(line.unitPriceAmount())).reduce(BigDecimal.ZERO, BigDecimal::add);
		return Optional.of(new ApprovedPurchaseRequestSnapshot(new TenantId(tenant), new WorkspaceId(workspace), new CustomerAccountId(pr.clientAccountId()),
				new BuyerMembershipId(uuid(pr.buyerMembershipId())), new PurchaseRequestId(purchaseRequestId), lines,
				PurchaseRequestPriority.from(pr.priority()), pr.requestedDeliveryDate(), pr.deliverySnapshot(), PaymentOption.from(pr.paymentOption()), pr.notes(), currency, total));
	}

	@Override
	public Optional<SalesOrderView> findBySourcePurchaseRequest(String tenantId, String workspaceId, String purchaseRequestId) {
		return jdbc.query(orderSql() + " where o.tenant_id=? and o.workspace_id=? and o.source_purchase_request_id=?",
				this::optionalDetail, uuid(tenantId), uuid(workspaceId), uuid(purchaseRequestId));
	}

	@Override
	public SalesOrderConversionPersistencePort.SalesOrderIdentity nextIdentity(String tenantId, String workspaceId) {
		UUID tenant = uuid(tenantId), workspace = uuid(workspaceId);
		int year = Year.now(java.time.ZoneOffset.UTC).getValue();
		long sequence = nextSequence(tenant, workspace, year);
		return new SalesOrderConversionPersistencePort.SalesOrderIdentity(new SalesOrderId(UUID.randomUUID().toString()),
				new SalesOrderNumber(String.format("SO-%04d-%06d", year, sequence)));
	}

	@Override
	public SalesOrderView persistConversion(SalesOrder aggregate, long purchaseRequestVersion, String actorMembershipId,
			String idempotencyKey, String note, long nowEpochMillis) {
		return persistConversion(aggregate, purchaseRequestVersion, actorMembershipId, idempotencyKey, note,
				nowEpochMillis, "");
	}

	@Override
	public SalesOrderView persistConversion(SalesOrder aggregate, long purchaseRequestVersion, String actorMembershipId,
			String idempotencyKey, String note, long nowEpochMillis, String requestHash) {
		return persistConversion(aggregate, purchaseRequestVersion, actorMembershipId, idempotencyKey,
			note, nowEpochMillis, requestHash, null);
	}

	@Override
	public SalesOrderView persistConversion(SalesOrder aggregate, long purchaseRequestVersion, String actorMembershipId,
			String idempotencyKey, String note, long nowEpochMillis, String requestHash,
			CurrentAccessContext actorContext) {
		UUID orderId = uuid(aggregate.id().value()), tenant = aggregate.tenantId().value(), workspace = aggregate.workspaceId().value();
		UUID request = uuid(aggregate.sourcePurchaseRequestId().value()), actor = uuid(actorMembershipId);
		PurchaseRequestTenderSnapshot requestTender = jdbc.query("select status,payment_option,buyer_wallet_beneficiary_identity_id,client_account_id,buyer_membership_id from sales.purchase_request where tenant_id=? and workspace_id=? and id=? for update",
				(org.springframework.jdbc.core.ResultSetExtractor<PurchaseRequestTenderSnapshot>) rs -> rs.next()
						? new PurchaseRequestTenderSnapshot(rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class),
							rs.getObject(4, UUID.class), rs.getObject(5, UUID.class)) : null,
				tenant, workspace, request);
		if (requestTender == null) throw new SalesResourceNotFoundException("purchase-request");
		String previousRequestStatus = requestTender.status();
		String snapshotPaymentOption = aggregate.paymentOption() == null ? null : aggregate.paymentOption().name();
		if (!java.util.Objects.equals(requestTender.paymentOption(), snapshotPaymentOption)
				|| !uuid(aggregate.clientAccountId().value()).equals(requestTender.clientAccountId())
				|| !aggregate.buyerMembershipId().value().equals(requestTender.buyerMembershipId())) {
			throw new CommercialBusinessException("PURCHASE_REQUEST_SNAPSHOT_CHANGED");
		}
		boolean systemWorkflow = isSystemWorkflowActor(actorContext);
		if (systemWorkflow && !"APPROVED".equals(previousRequestStatus)) {
			throw new SalesConcurrencyConflictException();
		}
		boolean awaitingPrepaidPayment = aggregate.paymentOption() == PaymentOption.PREPAID;
		if (aggregate.paymentOption() == PaymentOption.WALLET) {
			requireWalletReservations(actorContext);
			if (!"WALLET".equals(requestTender.paymentOption()) || requestTender.walletBeneficiaryIdentityId() == null) {
				throw new CommercialBusinessException("WALLET_TENDER_NOT_CONSENTED");
			}
			if (!"PEN".equalsIgnoreCase(aggregate.currency())) throw new CommercialBusinessException("WALLET_CURRENCY_UNSUPPORTED");
			if (aggregate.totalSnapshot().signum() <= 0) throw new CommercialBusinessException("WALLET_AMOUNT_INVALID");
		}
		String initialOrderStatus = awaitingPrepaidPayment ? "PENDING" : "CONFIRMED";
		long initialOrderVersion = awaitingPrepaidPayment ? 0 : 1;
		UUID commitmentId = jdbc.query("select id from sales.commercial_commitment where tenant_id=? and workspace_id=? and purchase_request_id=? and status='ACTIVE' for update",
				(org.springframework.jdbc.core.ResultSetExtractor<UUID>) rs -> rs.next() ? rs.getObject(1, UUID.class) : null,
				tenant, workspace, request);
		if (commitmentId == null) throw new CommercialBusinessException("PURCHASE_REQUEST_NOT_CONFIRMABLE");
		jdbc.update("insert into sales.sales_order (id,tenant_id,workspace_id,number,client_account_id,created_by_membership_id,buyer_membership_id,source_purchase_request_id,priority,requested_delivery_date,delivery_snapshot,payment_option,notes,currency,total_amount,status,confirmed_at,created_at,updated_at,version,commercial_commitment_id,origin_type) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PURCHASE_REQUEST')",
				orderId, tenant, workspace, aggregate.number().value(), uuid(aggregate.clientAccountId().value()), actor, aggregate.buyerMembershipId().value(), request, aggregate.priority().name(), aggregate.requestedDeliveryDate(), aggregate.deliverySnapshot(), aggregate.paymentOption() == null ? null : aggregate.paymentOption().name(), aggregate.notes(), aggregate.currency(), aggregate.totalSnapshot(), initialOrderStatus, awaitingPrepaidPayment ? null : timestamp(nowEpochMillis), timestamp(nowEpochMillis), timestamp(nowEpochMillis), initialOrderVersion, commitmentId);
		for (SalesOrderLine line : aggregate.lines()) jdbc.update("insert into sales.sales_order_line (id,sales_order_id,catalog_item_id,sku_id,product_family_id,sku_code_snapshot,product_family_code_snapshot,item_name_snapshot,presentation_snapshot,quantity,unit,unit_price_amount,unit_price_currency,line_subtotal,created_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
				UUID.randomUUID(), orderId, line.catalogItemId(), line.sellableSkuId(), line.productFamilyId(), line.skuCodeSnapshot(), line.productFamilyCodeSnapshot(), line.itemNameSnapshot(), line.presentationSnapshot(), line.quantity(), line.unit(), line.unitPriceAmount(), line.unitPriceCurrency(), line.lineSubtotal(), timestamp(nowEpochMillis));
		String expectedStatusPredicate = systemWorkflow ? "status='APPROVED'"
				: "status in ('SUBMITTED','CHANGES_PROPOSED','IN_REVIEW','APPROVED')";
		if (jdbc.update("update sales.purchase_request set status='CONVERTED',updated_at=?,version=version+1 where tenant_id=? and workspace_id=? and id=? and "
				+ expectedStatusPredicate + " and version=?",
				 timestamp(nowEpochMillis), tenant, workspace, request, purchaseRequestVersion) != 1) throw new SalesConcurrencyConflictException();
		commitments.convertForSalesOrder(tenant, workspace, request, orderId);
		if (aggregate.paymentOption() == PaymentOption.WALLET) {
			BuyerWalletReservationCommands wallet = requireWalletReservations(actorContext);
			Instant occurredAt = Instant.ofEpochMilli(nowEpochMillis);
			ReserveCommand reservation = new ReserveCommand(orderId,
					aggregate.buyerMembershipId().value(), uuid(aggregate.clientAccountId().value()),
					requestTender.walletBeneficiaryIdentityId(), aggregate.totalSnapshot(),
					"sales-order-wallet-reserve-" + orderId, occurredAt);
			if (systemWorkflow) {
				wallet.reserveForApprovedPurchaseRequestConversion(actorContext,
						new ApprovedPurchaseRequestReserveCommand(request, previousRequestStatus,
							requestTender.paymentOption(), requestTender.walletBeneficiaryIdentityId(), reservation));
			} else {
				wallet.reserveForSalesOrder(actorContext, reservation);
			}
			if (!awaitingPrepaidPayment) {
				TransitionCommand consumption = new TransitionCommand(orderId,
						"sales-order-wallet-consume-" + orderId, occurredAt);
				if (systemWorkflow) {
					wallet.consumeForApprovedPurchaseRequestConversion(actorContext, consumption);
				} else {
					wallet.consumeForPurchaseRequestConversion(actorContext, consumption);
				}
			}
		}
		if (!awaitingPrepaidPayment && aggregate.paymentOption() == PaymentOption.CREDIT_LINE) {
			if (receivables == null) throw new IllegalStateException("Tenant receivable command is not configured");
			receivables.postForCreditSalesOrder(tenant, workspace, orderId, uuid(aggregate.clientAccountId().value()),
					aggregate.totalSnapshot(), aggregate.currency(), Instant.ofEpochMilli(nowEpochMillis));
		}
		jdbc.update("insert into sales.purchase_request_event (id,purchase_request_id,tenant_id,workspace_id,actor_membership_id,event_type,from_status,to_status,occurred_at) values (?,?,?,?,?,'CONVERTED',?,'CONVERTED',?)",
				UUID.randomUUID(), request, tenant, workspace, actor, previousRequestStatus, timestamp(nowEpochMillis));
		jdbc.update("insert into sales.sales_order_event (id,sales_order_id,tenant_id,workspace_id,actor_membership_id,event_type,to_status,reason,occurred_at) values (?,?,?,?,?,'ORDER_CREATED',?,?,?)",
				UUID.randomUUID(), orderId, tenant, workspace, actor, initialOrderStatus, note, timestamp(nowEpochMillis));
		changeFeed.append(tenant.toString(), workspace.toString(), aggregate.clientAccountId().value(), "purchase_request", request.toString(), "sales.purchase-request.converted", "CONVERTED", nowEpochMillis, true);
		changeFeed.append(tenant.toString(), workspace.toString(), aggregate.clientAccountId().value(), "sales_order", orderId.toString(), "sales.sales-order.created", initialOrderStatus, nowEpochMillis, true);
		SalesOrderView created = find(tenant.toString(), workspace.toString(), null, orderId.toString()).orElseThrow();
		if (!awaitingPrepaidPayment) {
			canonicalOutbox.append("SALES_ORDER_CONFIRMED", "SalesOrder", orderId, tenant, workspace,
					Instant.ofEpochMilli(nowEpochMillis), "sales-order-" + orderId, null, "1.0",
					Map.of("salesOrderId", orderId, "salesOrderVersion", created.version(), "status", created.status()));
		}
		int inserted = jdbc.update("insert into sales.idempotency_record (id,tenant_id,workspace_id,actor_membership_id,operation,idempotency_key,resource_id,response_version,request_hash,created_at) values (?,?,?,?,?,?,?,?,?,?) on conflict (tenant_id,workspace_id,actor_membership_id,operation,idempotency_key) do nothing",
				UUID.randomUUID(), tenant, workspace, actor, "purchase-request-order-conversion", idempotencyKey, orderId, 0, requestHash, timestamp(nowEpochMillis));
		if (inserted != 1) {
			String existingHash = jdbc.queryForObject("select request_hash from sales.idempotency_record where tenant_id=? and workspace_id=? and actor_membership_id=? and operation='purchase-request-order-conversion' and idempotency_key=?", String.class, tenant, workspace, actor, idempotencyKey);
			if (existingHash != null && !existingHash.isBlank() && !existingHash.equalsIgnoreCase(requestHash)) {
				throw new SalesIdempotencyPayloadConflictException();
			}
			return findIdempotent(tenant.toString(), workspace.toString(), actor.toString(), idempotencyKey).orElseThrow();
		}
		try {
			insertResponseSnapshot(tenant, workspace, actor, idempotencyKey, objectMapper.writeValueAsString(created), nowEpochMillis);
		} catch (Exception exception) {
			throw new IllegalStateException("Sales Order idempotency snapshot could not be serialized", exception);
		}
		return created;
	}

	@Override
	public SalesPage<SalesOrderView> list(String tenantId, String workspaceId, String buyerAccountId, SalesOrderFilter filter) {
		return list(tenantId, workspaceId, buyerAccountId, null, filter);
	}

	@Override
	public SalesPage<SalesOrderView> listForSalesOwner(String tenantId, String workspaceId,
			SalesOrderSalesOwnerScope scope, SalesOrderFilter filter) {
		List<UUID> accountIds = salesOwnerAccountIds(scope);
		if (accountIds.isEmpty()) return new SalesPage<>(List.of(), filter.page(), filter.size(), 0);
		return list(tenantId, workspaceId, null, accountIds, filter);
	}

	private SalesPage<SalesOrderView> list(String tenantId, String workspaceId, String buyerAccountId,
			List<UUID> salesOwnerAccountIds, SalesOrderFilter filter) {
		String where = " where o.tenant_id=? and o.workspace_id=?"; List<Object> args = new ArrayList<>(List.of(uuid(tenantId), uuid(workspaceId)));
		if (buyerAccountId != null) { where += " and o.client_account_id=?"; args.add(uuid(buyerAccountId)); }
		if (salesOwnerAccountIds != null) {
			where += " and o.client_account_id in (" + placeholders(salesOwnerAccountIds.size()) + ")";
			args.addAll(salesOwnerAccountIds);
		}
		if (filter.status() != null) { where += " and o.status=?"; args.add(filter.status()); }
		if (!filter.statuses().isEmpty()) {
			where += " and o.status in (" + placeholders(filter.statuses().size()) + ")";
			args.addAll(filter.statuses());
		}
		if (filter.priority() != null && !filter.priority().isBlank()) { where += " and o.priority=?"; args.add(filter.priority()); }
		if (filter.clientAccountId() != null && !filter.clientAccountId().isBlank()) { where += " and o.client_account_id=?"; args.add(uuid(filter.clientAccountId())); }
		if (filter.search() != null && !filter.search().isBlank()) {
			String value = "%" + filter.search().toLowerCase(java.util.Locale.ROOT) + "%";
			List<String> customerIds = customers.findHistoricalIdsMatching(tenantId, workspaceId, filter.search());
			where += " and (lower(o.number) like ?";
			args.add(value);
			if (!customerIds.isEmpty()) {
				where += " or o.client_account_id in (" + customerIds.stream().map(ignored -> "?")
						.collect(java.util.stream.Collectors.joining(",")) + ")";
				customerIds.stream().map(SalesOrderPersistenceAdapter::uuid).forEach(args::add);
			}
			where += ")";
		}
		if (filter.createdFrom() != null) { where += " and o.created_at >= ?"; args.add(filter.createdFrom()); }
		if (filter.createdTo() != null) { where += " and o.created_at < ?"; args.add(filter.createdTo().plusDays(1)); }
		if (filter.requestedDeliveryFrom() != null) { where += " and o.requested_delivery_date >= ?"; args.add(filter.requestedDeliveryFrom()); }
		if (filter.requestedDeliveryTo() != null) { where += " and o.requested_delivery_date < ?"; args.add(filter.requestedDeliveryTo().plusDays(1)); }
		long total = jdbc.queryForObject("select count(*)" + orderFromSql() + where, Long.class, args.toArray());
		String orderBy = switch (filter.sort()) {
			case "createdAt,asc" -> "o.created_at asc,o.id asc";
			case "updatedAt,asc" -> "o.updated_at asc,o.id asc";
			case "updatedAt,desc" -> "o.updated_at desc,o.id desc";
			case "orderNumber,asc" -> "o.number asc,o.id asc";
			case "orderNumber,desc" -> "o.number desc,o.id desc";
			case "priority,asc" -> "o.priority asc,o.id asc";
			case "priority,desc" -> "o.priority desc,o.id desc";
			case "total,asc" -> "o.total_amount asc,o.id asc";
			case "total,desc" -> "o.total_amount desc,o.id desc";
			case "requestedDeliveryDate,asc" -> "o.requested_delivery_date asc nulls last,o.id asc";
			case "requestedDeliveryDate,desc" -> "o.requested_delivery_date desc nulls last,o.id desc";
			default -> "o.created_at desc,o.id desc";
		};
		List<Object> pageArgs = new ArrayList<>(args); pageArgs.add(filter.size()); pageArgs.add(filter.page() * filter.size());
		List<SalesOrderView> items = jdbc.query(orderSql() + where + " order by " + orderBy + " limit ? offset ?", (rs, row) -> summary(rs), pageArgs.toArray());
		return new SalesPage<>(items, filter.page(), filter.size(), total);
	}

	@Override
	public Optional<SalesOrderView> find(String tenantId, String workspaceId, String buyerAccountId, String id) {
		return find(tenantId, workspaceId, buyerAccountId, null, id);
	}

	@Override
	public Optional<SalesOrderView> findForSalesOwner(String tenantId, String workspaceId,
			SalesOrderSalesOwnerScope scope, String id) {
		List<UUID> accountIds = salesOwnerAccountIds(scope);
		if (accountIds.isEmpty()) return Optional.empty();
		return find(tenantId, workspaceId, null, accountIds, id);
	}

	private Optional<SalesOrderView> find(String tenantId, String workspaceId, String buyerAccountId,
			List<UUID> salesOwnerAccountIds, String id) {
		String where = " where o.tenant_id=? and o.workspace_id=?";
		List<Object> args = new ArrayList<>(List.of(uuid(tenantId), uuid(workspaceId)));
		if (buyerAccountId != null) { where += " and o.client_account_id=?"; args.add(uuid(buyerAccountId)); }
		if (salesOwnerAccountIds != null) {
			where += " and o.client_account_id in (" + placeholders(salesOwnerAccountIds.size()) + ")";
			args.addAll(salesOwnerAccountIds);
		}
		args.add(uuid(id));
		return jdbc.query(orderSql() + where + " and o.id=?", this::optionalDetail, args.toArray());
	}

	@Override
	public List<SalesOrderEventView> events(String tenantId, String workspaceId, String buyerAccountId, String id) {
		find(tenantId, workspaceId, buyerAccountId, id).orElseThrow(() -> new SalesResourceNotFoundException("sales-order"));
		return jdbc.query("select id,event_type,from_status,to_status,reason,actor_membership_id,occurred_at from sales.sales_order_event where tenant_id=? and workspace_id=? and sales_order_id=? order by occurred_at,id",
				(rs, row) -> new SalesOrderEventView(rs.getObject(1).toString(), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getObject(6).toString(), rs.getTimestamp(7).toInstant()), uuid(tenantId), uuid(workspaceId), uuid(id));
	}

	@Override
	public List<SalesOrderEventView> eventsForSalesOwner(String tenantId, String workspaceId,
			SalesOrderSalesOwnerScope scope, String id) {
		List<UUID> accountIds = salesOwnerAccountIds(scope);
		if (accountIds.isEmpty()) throw new SalesResourceNotFoundException("sales-order");
		find(tenantId, workspaceId, null, accountIds, id)
				.orElseThrow(() -> new SalesResourceNotFoundException("sales-order"));
		List<Object> args = new ArrayList<>(List.of(uuid(tenantId), uuid(workspaceId), uuid(id)));
		args.add(uuid(tenantId));
		args.add(uuid(workspaceId));
		args.addAll(accountIds);
		return jdbc.query("select e.id,e.event_type,e.from_status,e.to_status,e.reason,e.actor_membership_id,e.occurred_at "
				+ "from sales.sales_order_event e join sales.sales_order o "
				+ "on o.tenant_id=e.tenant_id and o.workspace_id=e.workspace_id and o.id=e.sales_order_id "
				+ "where e.tenant_id=? and e.workspace_id=? and e.sales_order_id=? "
				+ "and o.tenant_id=? and o.workspace_id=? and o.client_account_id in (" + placeholders(accountIds.size()) + ") "
				+ "order by e.occurred_at,e.id",
				(rs, row) -> new SalesOrderEventView(rs.getObject(1).toString(), rs.getString(2), rs.getString(3),
						rs.getString(4), rs.getString(5), rs.getObject(6).toString(), rs.getTimestamp(7).toInstant()),
				args.toArray());
	}

	@Override
	public SalesPage<FulfillmentCandidateView> fulfillmentCandidates(String tenantId, String workspaceId, SalesOrderFilter filter) {
		String where = " where o.tenant_id=? and o.workspace_id=? and o.status='CONFIRMED'"; List<Object> args = new ArrayList<>(List.of(uuid(tenantId), uuid(workspaceId)));
		long total = jdbc.queryForObject("select count(*) from sales.sales_order o" + where, Long.class, args.toArray());
		List<Object> pageArgs = new ArrayList<>(args); pageArgs.add(filter.size()); pageArgs.add(filter.page() * filter.size());
		List<FulfillmentCandidateView> items = jdbc.query("select o.id,o.number,o.client_account_id,o.version from sales.sales_order o" + where + " order by o.created_at desc,o.id desc limit ? offset ?",
				(rs, row) -> candidate(rs), pageArgs.toArray());
		return new SalesPage<>(items, filter.page(), filter.size(), total);
	}

	private Optional<SalesOrderView> findIdempotent(String tenant, String workspace, String actor, String key) {
		return jdbc.query("select record.resource_id,coalesce(response.response_json,record.response_json) "
				+ "from sales.idempotency_record record left join sales.idempotency_response response "
				+ "on response.tenant_id=record.tenant_id and response.workspace_id=record.workspace_id "
				+ "and response.actor_membership_id=record.actor_membership_id and response.operation=record.operation "
				+ "and response.idempotency_key=record.idempotency_key "
				+ "where record.tenant_id=? and record.workspace_id=? and record.actor_membership_id=? and record.operation='purchase-request-order-conversion' and record.idempotency_key=?",
				rs -> rs.next() ? replaySnapshot(rs.getString(2), tenant, workspace, rs.getObject(1).toString()) : Optional.empty(),
				uuid(tenant), uuid(workspace), uuid(actor), key);
	}
	private Optional<SalesOrderView> replaySnapshot(String json, String tenant, String workspace, String resourceId) {
		if (json == null || json.isBlank()) return find(tenant, workspace, null, resourceId);
		try { return Optional.of(objectMapper.readValue(json, SalesOrderView.class)); }
		catch (Exception exception) { throw new IllegalStateException("Sales Order idempotency snapshot is invalid", exception); }
	}
	private void insertResponseSnapshot(UUID tenant, UUID workspace, UUID actor, String key, String json, long epoch) {
		jdbc.update("insert into sales.idempotency_response (tenant_id,workspace_id,actor_membership_id,operation,idempotency_key,response_json,created_at) values (?,?,?,?,?,?,?) on conflict (tenant_id,workspace_id,actor_membership_id,operation,idempotency_key) do nothing",
				tenant, workspace, actor, "purchase-request-order-conversion", key, json, timestamp(epoch));
	}
	private void lockConversionIdempotency(String tenant, String workspace, String actor, String key) {
		jdbc.query("select pg_advisory_xact_lock(hashtext(?))", (org.springframework.jdbc.core.ResultSetExtractor<Void>) rs -> null,
				tenant + "|" + workspace + "|" + actor + "|purchase-request-order-conversion|" + key);
	}
	private SalesOrder aggregate(SalesOrderView view) {
		List<SalesOrderLine> lines = view.lines().stream().map(line -> new SalesOrderLine(line.catalogItemId(), line.itemName(), line.presentation(), line.quantity(), line.unit(), line.unitPriceAmount(), line.unitPriceCurrency(), line.lineSubtotal(), parseUuid(line.skuId()), parseUuid(line.familyId()), line.skuCode(), line.familyCode())).toList();
		return SalesOrder.rehydrate(new SalesOrderId(view.id()), new SalesOrderNumber(view.number()), new TenantId(view.tenantId()), new WorkspaceId(view.workspaceId()), new CustomerAccountId(view.clientAccountId()), view.buyerMembershipId() == null ? null : new BuyerMembershipId(uuid(view.buyerMembershipId())), view.sourcePurchaseRequestId() == null ? null : new PurchaseRequestId(view.sourcePurchaseRequestId()), new MembershipId(uuid(view.createdByMembershipId())), lines, view.priority(), view.requestedDeliveryDate(), view.deliverySnapshot(), view.paymentOption(), view.notes(), view.currency(), view.total(), view.createdAt(), SalesOrderStatus.valueOf(view.status()), view.confirmedAt(), view.rejectedAt(), view.cancelledAt(), view.rejectionReason(), view.version());
	}
	private long nextSequence(UUID tenant, UUID workspace, int year) {
		jdbc.update("insert into sales.sales_order_sequence (tenant_id,workspace_id,order_year,next_value) values (?,?,?,1) on conflict do nothing", tenant, workspace, year);
		Long value = jdbc.queryForObject("select next_value from sales.sales_order_sequence where tenant_id=? and workspace_id=? and order_year=? for update", Long.class, tenant, workspace, year);
		jdbc.update("update sales.sales_order_sequence set next_value=? where tenant_id=? and workspace_id=? and order_year=?", value + 1, tenant, workspace, year);
		return value;
	}
	private String orderFromSql() { return " from sales.sales_order o"; }
	private static List<UUID> salesOwnerAccountIds(SalesOrderSalesOwnerScope scope) {
		if (scope == null || scope.activeClientAccountIds().isEmpty()) return List.of();
		return scope.activeClientAccountIds().stream().sorted().toList();
	}
	private static String placeholders(int count) {
		return String.join(",", java.util.Collections.nCopies(count, "?"));
	}
	private String orderSql() { return "select o.id,o.number,o.tenant_id,o.workspace_id,o.client_account_id,o.created_by_membership_id,o.buyer_membership_id,o.source_purchase_request_id,o.priority,o.requested_delivery_date,o.delivery_snapshot,o.payment_option,o.notes,o.currency,o.total_amount,o.status,o.created_at,o.updated_at,o.confirmed_at,o.rejected_at,o.cancelled_at,o.rejection_reason,o.version,o.commercial_commitment_id,o.origin_type" + orderFromSql(); }
	private SalesOrderView summary(ResultSet rs) throws java.sql.SQLException { return new SalesOrderView(rs.getObject(1).toString(), rs.getString(2), rs.getObject(3).toString(), rs.getObject(4).toString(), rs.getObject(5).toString(), rs.getObject(6).toString(), stringUuid(rs.getObject(7)), stringUuid(rs.getObject(8)), com.nexa.api.salescommitment.domain.model.purchaserequest.PurchaseRequestPriority.from(rs.getString(9)), rs.getObject(10, java.time.LocalDate.class), rs.getString(11), com.nexa.api.salescommitment.domain.model.purchaserequest.PaymentOption.from(rs.getString(12)), rs.getString(13), rs.getString(14), rs.getBigDecimal(15), rs.getString(16), rs.getTimestamp(17).toInstant(), rs.getTimestamp(18).toInstant(), rs.getTimestamp(19) == null ? null : rs.getTimestamp(19).toInstant(), rs.getTimestamp(20) == null ? null : rs.getTimestamp(20).toInstant(), rs.getTimestamp(21) == null ? null : rs.getTimestamp(21).toInstant(), rs.getString(22), rs.getLong(23), List.of(), rs.getString(25), stringUuid(rs.getObject(24))); }
	private Optional<SalesOrderView> optionalDetail(ResultSet rs) throws java.sql.SQLException { return rs.next() ? Optional.of(detail(rs)) : Optional.empty(); }
	private SalesOrderView detail(ResultSet rs) throws java.sql.SQLException { SalesOrderView summary = summary(rs); List<SalesOrderLineView> lines = jdbc.query("select catalog_item_id,item_name_snapshot,presentation_snapshot,quantity,unit,unit_price_amount,unit_price_currency,line_subtotal,sku_id,product_family_id,sku_code_snapshot,product_family_code_snapshot from sales.sales_order_line where sales_order_id=? order by created_at,id", (line, row) -> new SalesOrderLineView(line.getString(1), line.getString(2), line.getString(3), line.getBigDecimal(4), line.getString(5), line.getBigDecimal(6), line.getString(7), line.getBigDecimal(8), stringUuid(line.getObject(9)), stringUuid(line.getObject(10)), line.getString(11), line.getString(12)), uuid(summary.id())); return new SalesOrderView(summary.id(), summary.number(), summary.tenantId(), summary.workspaceId(), summary.clientAccountId(), summary.createdByMembershipId(), summary.buyerMembershipId(), summary.sourcePurchaseRequestId(), summary.priority(), summary.requestedDeliveryDate(), summary.deliverySnapshot(), summary.paymentOption(), summary.notes(), summary.currency(), summary.total(), summary.status(), summary.createdAt(), summary.updatedAt(), summary.confirmedAt(), summary.rejectedAt(), summary.cancelledAt(), summary.rejectionReason(), summary.version(), lines, summary.originType(), summary.commercialCommitmentId()); }
	private FulfillmentCandidateView candidate(ResultSet rs) throws java.sql.SQLException { String id = rs.getObject(1).toString(); List<FulfillmentCandidateView.Line> lines = jdbc.query("select catalog_item_id,item_name_snapshot,quantity,unit from sales.sales_order_line where sales_order_id=? order by created_at,id", (line, row) -> new FulfillmentCandidateView.Line(line.getString(1), line.getString(2), line.getBigDecimal(3), line.getString(4)), uuid(id)); return new FulfillmentCandidateView(id, rs.getString(2), rs.getObject(3).toString(), "AWAITING_INVENTORY_RESERVATION", rs.getLong(4), lines); }
	private record PurchaseRequestRow(String clientAccountId, String buyerMembershipId, String status, long version, String priority,
			java.time.LocalDate requestedDeliveryDate, String deliverySnapshot, String paymentOption, String notes, Instant expiresAt) { }
	private record PurchaseRequestLineRow(String catalogItemId, String itemName, String presentation, BigDecimal quantity,
			String unit, BigDecimal price, String currency, UUID skuId, UUID familyId, String skuCode, String familyCode) { }
	private record PurchaseRequestTenderSnapshot(String status, String paymentOption, UUID walletBeneficiaryIdentityId,
			UUID clientAccountId, UUID buyerMembershipId) { }
	private static UUID parseUuid(String value) { return value == null || value.isBlank() ? null : UUID.fromString(value); }
	private static String stringUuid(Object value) { return value == null ? null : value.toString(); }
	private static UUID uuid(String value) { return UUID.fromString(value); }
	private BuyerWalletReservationCommands requireWalletReservations(CurrentAccessContext actorContext) {
		if (walletReservations == null || actorContext == null) {
			throw new com.nexa.api.payments.application.publicapi.BuyerWalletStoreUnavailableException();
		}
		return walletReservations;
	}
	private static boolean isSystemWorkflowActor(CurrentAccessContext actorContext) {
		return actorContext != null && actorContext.surface() == Surface.PLATFORM
				&& actorContext.hasRoleCode("system_workflow");
	}
	private static String walletTransitionIdempotencyKey(String action, UUID salesOrderId) {
		return "sales-order-wallet-" + action + "-" + salesOrderId;
	}
	private static Timestamp timestamp(long epoch) { return Timestamp.from(Instant.ofEpochMilli(epoch)); }
	private static Timestamp timestamp(Instant instant) { return Timestamp.from(instant); }
	private static String sha256(String value) {
		try {
			return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is required", exception);
		}
	}
	private record TransitionOrigin(String status, String origin, UUID commitment) { }

}
