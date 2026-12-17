package com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jpa;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.VerifiedMembershipResolutionPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.AuthorizationResolutionPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.AuthorizationResolutionRequest;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.TenantId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.UserId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.WorkspaceId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.membership.Membership;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.MembershipRole;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.membership.MembershipStatus;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.membership.VerifiedMembership;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.tenant.TenantStatus;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.workspace.WorkspaceStatus;
import org.springframework.stereotype.Repository;
import org.springframework.context.annotation.Profile;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Repository
@Profile("!test")
public class JpaVerifiedMembershipResolutionAdapter implements VerifiedMembershipResolutionPort {
	private final WorkspaceMembershipJpaRepository memberships;
	private final AuthorizationResolutionPort authorization;

	public JpaVerifiedMembershipResolutionAdapter(WorkspaceMembershipJpaRepository memberships,
			AuthorizationResolutionPort authorization) {
		this.memberships = memberships;
		this.authorization = authorization;
	}

	@Override
	public Optional<VerifiedMembership> resolve(UserId userId, TenantId tenantId, WorkspaceId workspaceId) {
		try {
			return memberships.findScope(userId.value(), tenantId.value(), workspaceId.value()).map(scope -> {
				MembershipId membershipId = new MembershipId(scope.getMembershipId().toString());
				Set<MembershipRole> fixedRoles = Arrays.stream(scope.getFixedRoles().split(","))
						.map(this::fixedRoleOrNull).filter(Objects::nonNull).collect(Collectors.toUnmodifiableSet());
				var effective = authorization.resolve(new AuthorizationResolutionRequest(membershipId, userId,
						tenantId, workspaceId, scope.getMembershipType(), fixedRoles, scope.getMembershipVersion()));
				Membership resolved = new Membership(membershipId, userId, tenantId, workspaceId, fixedRoles,
						effective.roleCodes(), effective.roleDefinitionIds(), MembershipStatus.from(scope.getMembershipStatus()),
						effective.authorizationVersion());
				return new VerifiedMembership(resolved, TenantStatus.from(scope.getTenantStatus()),
						WorkspaceStatus.from(scope.getWorkspaceStatus()), effective);
			});
		} catch (IllegalArgumentException exception) {
			return Optional.empty();
		}
	}

	private MembershipRole fixedRoleOrNull(String code) {
		try { return MembershipRole.from(code); }
		catch (RuntimeException ignored) { return null; }
	}
}
