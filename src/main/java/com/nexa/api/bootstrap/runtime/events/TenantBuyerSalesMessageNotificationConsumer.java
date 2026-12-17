package com.nexa.api.bootstrap.runtime.events;

import com.nexa.api.bootstrap.runtime.boundaries.TenantBusinessTraceabilityBindingsFactory;
import com.nexa.api.customerbuyerrelationships.application.port.out.BuyerSalesMessagePersistencePort;
import com.nexa.api.customerbuyerrelationships.application.publicapi.BuyerSalesMessageSent;
import com.nexa.api.customerbuyerrelationships.tenantdatabase.TenantBuyerSalesMessagePersistenceFactory;
import com.nexa.api.customerbuyerrelationships.tenantdatabase.TenantCustomerAccountQueryFactory;
import com.nexa.api.notifications.application.publicapi.NotificationProjectionModels.NotificationProjection;
import com.nexa.api.notifications.application.publicapi.NotificationRecipientPreflightPort;
import com.nexa.api.notifications.application.publicapi.PreflightedNotificationRecipients;
import com.nexa.api.notifications.tenantdatabase.TenantNotificationBusinessBindingsFactory;
import com.nexa.api.shared.events.TenantOutboxEvent;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipRole;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;
import java.util.UUID;

/** Delivers a committed message notice to the exact active recipient. */
@Component
@Profile("local")
@ConditionalOnProperty(name = {"nexa.tenant-business.business-traceability.enabled",
        "nexa.tenant-business.notifications.enabled"}, havingValue = "true")
public final class TenantBuyerSalesMessageNotificationConsumer implements TenantOutboxEventConsumer {
    private final TenantBuyerSalesMessagePersistenceFactory messages;
    private final NotificationRecipientPreflightPort recipientPreflight;
    private final TenantNotificationBusinessBindingsFactory notifications;
    private final TenantBusinessTraceabilityBindingsFactory traceability;
    private final TenantCustomerAccountQueryFactory customerAccounts;
    private final ObjectMapper mapper;

    public TenantBuyerSalesMessageNotificationConsumer(TenantBuyerSalesMessagePersistenceFactory messages,
            NotificationRecipientPreflightPort recipientPreflight, TenantNotificationBusinessBindingsFactory notifications,
            TenantBusinessTraceabilityBindingsFactory traceability, TenantCustomerAccountQueryFactory customerAccounts,
            ObjectMapper mapper) {
        this.messages = messages;
        this.recipientPreflight = recipientPreflight;
        this.notifications = notifications;
        this.traceability = traceability;
        this.customerAccounts = customerAccounts;
        this.mapper = mapper;
    }

    @Override
    public String consumerName() { return "notifications-buyer-sales-message-v1"; }

    @Override
    public Set<String> eventTypes() { return Set.of(BuyerSalesMessageSent.EVENT_TYPE); }

    @Override
    public AfterTenantRead readTenantSnapshot(JdbcTemplate tenantJdbc, TenantOutboxEvent event) {
        if (!BuyerSalesMessageSent.EVENT_TYPE.equals(event.eventType())
                || !BuyerSalesMessageSent.AGGREGATE_TYPE.equals(event.aggregateType())) {
            throw new IllegalArgumentException("Unexpected Buyer and Sales message event");
        }
        BuyerSalesMessageSent message = mapper.readValue(event.payload(), BuyerSalesMessageSent.class);
        UUID tenantId = event.tenantId();
        UUID workspaceId = event.workspaceId();
        UUID membershipId = message.recipientMembershipId();
        MembershipRole role = switch (message.senderKind()) {
            case BUYER -> MembershipRole.SALES;
            case SALES -> MembershipRole.BUYER;
        };
        return () -> {
            boolean eligible = recipientPreflight.isEligibleMessageRecipient(tenantId, workspaceId, membershipId, role);
            return (jdbc, transactionManager, current) -> {
                if (!event.equals(current)) {
                    throw new IllegalStateException("Buyer and Sales message escaped its preflighted Tenant event");
                }
                if (!eligible || !isCurrentRecipient(messages.bindTo(jdbc), message, tenantId, workspaceId, role)) return;
                var recipients = new PreflightedNotificationRecipients(tenantId, workspaceId, Set.of(membershipId));
                var projection = new NotificationProjection(event.eventId().toString(), tenantId.toString(),
                        workspaceId.toString(), message.clientAccountId().toString(), event.aggregateType(),
                        event.aggregateId().toString(), event.eventType(), null, event.occurredAt(),
                        Set.of(membershipId.toString()), event.payloadSha256());
                notifications.bindTo(jdbc, transactionManager, recipients, customerAccounts.bindTo(jdbc),
                        traceability.bindTo(jdbc).canonicalOutbox()).projection().project(projection);
            };
        };
    }

    private static boolean isCurrentRecipient(BuyerSalesMessagePersistencePort messages, BuyerSalesMessageSent message,
            UUID tenantId, UUID workspaceId, MembershipRole role) {
        UUID accountId = message.clientAccountId();
        UUID recipientId = message.recipientMembershipId();
        if (role == MembershipRole.BUYER) {
            return messages.isActiveBuyerRecipient(tenantId, workspaceId, accountId, recipientId);
        }
        return messages.findActiveAccountSalesOwner(tenantId, workspaceId, accountId).filter(recipientId::equals).isPresent();
    }
}
