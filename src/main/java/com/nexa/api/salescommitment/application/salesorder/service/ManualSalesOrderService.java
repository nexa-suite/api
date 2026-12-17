package com.nexa.api.salescommitment.application.salesorder.service;

import com.nexa.api.salescommitment.application.exception.IdempotencyKeyRequiredException;
import com.nexa.api.salescommitment.application.port.CommercialCommitmentPort;
import com.nexa.api.salescommitment.application.salesorder.model.CreateManualSalesOrderCommand;
import com.nexa.api.salescommitment.application.salesorder.model.ManualSalesOrderView;
import com.nexa.api.salescommitment.application.salesorder.port.ManualSalesOrderPersistencePort;
import com.nexa.api.salescommitment.application.salesorder.port.ManualSalesOrderUseCase;
import com.nexa.api.salescommitment.application.policy.BuyerDeliveryLeadBusinessPolicy;
import com.nexa.api.salescommitment.application.workflow.SalesSnapshotAssembler;
import com.nexa.api.customerbuyerrelationships.contract.CustomerAccountId;
import com.nexa.api.salescommitment.domain.model.salesorder.ManualSalesOrder;
import com.nexa.api.salescommitment.domain.model.purchaserequest.PaymentOption;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.Permission;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.TenantId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.WorkspaceId;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;

/** Creates direct Sales orders after resolving every cross-context fact into snapshots. */
public class ManualSalesOrderService implements ManualSalesOrderUseCase {
    private static final BuyerDeliveryLeadBusinessPolicy DELIVERY_LEAD_POLICY = new BuyerDeliveryLeadBusinessPolicy();
    private final SalesSnapshotAssembler snapshots;
    private final ManualSalesOrderPersistencePort persistence;
    private final CommercialCommitmentPort commitments;
    private final Clock clock;

    public ManualSalesOrderService(SalesSnapshotAssembler snapshots, ManualSalesOrderPersistencePort persistence,
                                   CommercialCommitmentPort commitments, Clock clock) {
        this.snapshots = snapshots;
        this.persistence = persistence;
        this.commitments = Objects.requireNonNull(commitments, "Commercial commitment is required");
        this.clock = Objects.requireNonNull(clock, "Application clock is required");
    }

    @Override
    @Transactional
    public ManualSalesOrderView create(CurrentAccessContext context, CreateManualSalesOrderCommand command,
                                       String idempotencyKey) {
        requireCommercialWrite(context);
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 160) {
            throw new IdempotencyKeyRequiredException();
        }
        if (command == null) throw new IllegalArgumentException("Manual sales order command is required");
        if (command.paymentOption() == PaymentOption.WALLET) {
            throw new com.nexa.api.salescommitment.application.exception.CommercialBusinessException(
                    "WALLET_TENDER_PURCHASE_REQUEST_ONLY");
        }

        String tenant = context.tenantId().toString();
        String workspace = context.workspaceId().toString();
        String actor = context.membershipId().toString();
        String requestHash = requestHash(command);
        var replay = persistence.findByIdempotency(tenant, workspace, actor, idempotencyKey, requestHash);
        if (replay.isPresent()) return replay.get();
        DELIVERY_LEAD_POLICY.validate(command.requestedDeliveryDate(), clock);

        var assembled = snapshots.manual(context, command.clientAccountId(), command.addressId(), command.manualAddress(),
                command.requestedDeliveryDate(), command.deliveryNotes(), command.notes(), command.warehouseId(), command.routeProvider(),
                command.paymentOption(), command.priority(), command.currency(), command.lines());
        Instant now = clock.instant();
        var identity = persistence.nextIdentity(tenant, workspace);
        var order = ManualSalesOrder.create(identity.id(), identity.number(),
                new TenantId(context.tenantId().value()), new WorkspaceId(context.workspaceId().value()),
                new CustomerAccountId(assembled.snapshot().commercial().clientAccountId()),
                new MembershipId(context.membershipId().value()), assembled.lines(), assembled.priority(),
                assembled.snapshot(), now);
        var commitmentId = commitments.prepareForManualOrder(order);
        ManualSalesOrderView saved = persistence.save(order, commitmentId, actor, idempotencyKey, requestHash, now.toEpochMilli());
        commitments.finalizeForManualOrder(order, commitmentId);
        return saved;
    }

    private static void requireCommercialWrite(CurrentAccessContext context) {
        context.requirePermission(Permission.SALES_WRITE);
    }

    private static String requestHash(CreateManualSalesOrderCommand command) {
        StringBuilder canonical = new StringBuilder();
        append(canonical, command.clientAccountId());
        append(canonical, command.addressId());
        append(canonical, command.manualAddress());
        append(canonical, command.requestedDeliveryDate());
        append(canonical, command.deliveryNotes());
        append(canonical, command.warehouseId());
        append(canonical, command.routeProvider());
        append(canonical, command.paymentOption());
        append(canonical, command.priority());
        append(canonical, command.currency());
        append(canonical, command.notes());
        for (var line : command.lines()) {
            append(canonical, line.skuId());
            append(canonical, line.catalogItemId());
            append(canonical, line.quantity());
            append(canonical, line.unit());
            append(canonical, line.notes());
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required", exception);
        }
    }

    private static void append(StringBuilder canonical, Object value) {
        String text = value == null ? "<null>" : value.toString().trim();
        canonical.append(text.length()).append(':').append(text).append('|');
    }
}
