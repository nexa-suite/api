package com.nexa.api.salescommitment.application;

import com.nexa.api.salescommitment.SalesTestFixtures;
import com.nexa.api.salescommitment.application.salesorder.model.CreateManualSalesOrderCommand;
import com.nexa.api.salescommitment.application.port.CommercialCommitmentPort;
import com.nexa.api.salescommitment.application.salesorder.model.ManualSalesOrderView;
import com.nexa.api.salescommitment.application.salesorder.model.SalesOrderLineView;
import com.nexa.api.salescommitment.application.salesorder.port.ManualSalesOrderPersistencePort;
import com.nexa.api.salescommitment.application.policy.BuyerDeliveryLeadBusinessPolicy;
import com.nexa.api.salescommitment.application.salesorder.service.ManualSalesOrderSnapshotViewMapper;
import com.nexa.api.salescommitment.application.salesorder.service.ManualSalesOrderService;
import com.nexa.api.salescommitment.application.exception.MinimumDeliveryLeadBusinessDaysViolationException;
import com.nexa.api.salescommitment.domain.model.purchaserequest.PaymentOption;
import com.nexa.api.salescommitment.domain.model.purchaserequest.PurchaseRequestPriority;
import com.nexa.api.salescommitment.domain.model.salesorder.ManualSalesOrder;
import com.nexa.api.salescommitment.domain.model.salesorder.SalesOrderId;
import com.nexa.api.salescommitment.domain.model.salesorder.SalesOrderNumber;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ManualSalesOrderServiceTests {
    @Test
    void manualOrderRejectsTooSoonDeliveryBeforeSnapshotOrPersistence() {
        CapturingPersistence persistence = new CapturingPersistence();
        CommercialCommitmentPort commitments = mock(CommercialCommitmentPort.class);
        Clock clock = Clock.fixed(Instant.parse("2026-10-29T17:00:00Z"), ZoneOffset.UTC);
        ManualSalesOrderService service = new ManualSalesOrderService(SalesTestFixtures.assembler(), persistence, commitments, clock);
        CreateManualSalesOrderCommand command = new CreateManualSalesOrderCommand(SalesTestFixtures.ACCOUNT,
                SalesTestFixtures.ADDRESS.toString(), null, LocalDate.of(2026, 11, 4), "Dock 2",
                SalesTestFixtures.WAREHOUSE.toString(), "LOCAL", PaymentOption.CREDIT_LINE,
                PurchaseRequestPriority.HIGH, "PEN", "Call before loading",
                List.of(new CreateManualSalesOrderCommand.Line("ITEM-001", BigDecimal.valueOf(3), "bag", null)));

        assertThatThrownBy(() -> service.create(SalesTestFixtures.salesContext(), command, "manual-key-early"))
                .isInstanceOf(MinimumDeliveryLeadBusinessDaysViolationException.class);

        assertThat(persistence.identityCalls).isZero();
        assertThat(persistence.saveCalls).isZero();
        verifyNoInteractions(commitments);
    }

    @Test
    void manualOrderUsesIdempotencyBeforeAllocatingASecondIdentity() {
        CapturingPersistence persistence = new CapturingPersistence();
        CommercialCommitmentPort commitments = mock(CommercialCommitmentPort.class);
        Clock initialClock = Clock.fixed(Instant.parse("2099-10-29T17:00:00Z"), ZoneOffset.UTC);
        LocalDate requestedDate = new BuyerDeliveryLeadBusinessPolicy().minimumAllowedDeliveryDate(initialClock);
        CreateManualSalesOrderCommand command = new CreateManualSalesOrderCommand(SalesTestFixtures.ACCOUNT,
                SalesTestFixtures.ADDRESS.toString(), null, requestedDate, "Dock 2",
                SalesTestFixtures.WAREHOUSE.toString(), "LOCAL", PaymentOption.CREDIT_LINE,
                PurchaseRequestPriority.HIGH, "PEN", "Call before loading",
                List.of(new CreateManualSalesOrderCommand.Line("ITEM-001", BigDecimal.valueOf(3), "bag", null)));

        ManualSalesOrderService service = new ManualSalesOrderService(SalesTestFixtures.assembler(), persistence, commitments, initialClock);
        UUID commitmentId = UUID.randomUUID();
        when(commitments.prepareForManualOrder(any(ManualSalesOrder.class))).thenReturn(commitmentId);
        ManualSalesOrderView first = service.create(SalesTestFixtures.salesContext(), command, "manual-key-1");
        Clock laterClock = Clock.fixed(Instant.parse("2099-10-31T17:00:00Z"), ZoneOffset.UTC);
        assertThat(new BuyerDeliveryLeadBusinessPolicy().minimumAllowedDeliveryDate(laterClock))
                .isAfter(requestedDate);
        ManualSalesOrderService replayService = new ManualSalesOrderService(SalesTestFixtures.assembler(), persistence, commitments, laterClock);
        ManualSalesOrderView replay = replayService.create(SalesTestFixtures.salesContext(), command, "manual-key-1");

        assertThat(replay.id()).isEqualTo(first.id());
        assertThat(replay.snapshot().delivery().address().address().line()).isEqualTo("Av. Lima 123");
        assertThat(replay.snapshot().commercial().credit().available()).isEqualByComparingTo("900");
        assertThat(persistence.identityCalls).isEqualTo(1);
        assertThat(persistence.saveCalls).isEqualTo(1);
        verify(commitments).prepareForManualOrder(any(ManualSalesOrder.class));
        verify(commitments).finalizeForManualOrder(any(ManualSalesOrder.class), org.mockito.ArgumentMatchers.eq(commitmentId));
    }

    private static final class CapturingPersistence implements ManualSalesOrderPersistencePort {
        private ManualSalesOrderView saved;
        private String hash;
        private int identityCalls;
        private int saveCalls;

        @Override
        public Optional<ManualSalesOrderView> findByIdempotency(String tenant, String workspace, String actor,
                                                                String key, String requestHash) {
            return saved == null ? Optional.empty() : Optional.of(saved);
        }

        @Override
        public SalesOrderIdentity nextIdentity(String tenant, String workspace) {
            identityCalls++;
            return new SalesOrderIdentity(new SalesOrderId("SO-ID-1"), new SalesOrderNumber("SO-2026-000001"));
        }

        @Override
        public ManualSalesOrderView save(ManualSalesOrder order, UUID commitmentId, String actor, String key, String requestHash, long now) {
            saveCalls++;
            hash = requestHash;
            List<SalesOrderLineView> lines = order.lines().stream().map(line -> new SalesOrderLineView(line.catalogItemId(),
                    line.itemNameSnapshot(), line.presentationSnapshot(), line.quantity(), line.unit(), line.unitPriceAmount(),
                    line.unitPriceCurrency(), line.lineSubtotal())).toList();
            saved = new ManualSalesOrderView(order.id().value(), order.number().value(), order.tenantId().toString(),
                    order.workspaceId().toString(), order.clientAccountId().value(), order.createdByMembershipId().toString(),
                    order.priority(), order.requestedDeliveryDate(), ManualSalesOrderSnapshotViewMapper.toView(order.snapshot()),
                    order.snapshot().payment().currency(),
                    order.total(), order.status().name(), order.createdAt(), Instant.ofEpochMilli(now), order.version(), lines);
            return saved;
        }
    }
}
