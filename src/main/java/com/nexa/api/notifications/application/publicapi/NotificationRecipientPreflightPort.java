package com.nexa.api.notifications.application.publicapi;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipRole;

import java.util.Set;
import java.util.UUID;

/** Resolves current, authorized notification recipients from central Tenant-owned sources. */
@org.springframework.modulith.NamedInterface(value = "notification-projections", propagate = false)
public interface NotificationRecipientPreflightPort {
    Set<UUID> findEligibleMembershipIds(UUID tenantId, UUID workspaceId, String eventType,
            String aggregateType, UUID aggregateId, UUID clientAccountId, Set<UUID> tenantBuyerMembershipIds);

    boolean isEligibleMessageRecipient(UUID tenantId, UUID workspaceId, UUID membershipId, MembershipRole role);
}
