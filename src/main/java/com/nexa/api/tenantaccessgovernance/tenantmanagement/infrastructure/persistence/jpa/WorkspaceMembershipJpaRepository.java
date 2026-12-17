package com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jpa;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface WorkspaceMembershipJpaRepository extends JpaRepository<WorkspaceMembershipJpaEntity, UUID> {
	@Query(value = """
			select m.id as "membershipId", m.membership_type as "membershipType",
			       m.status as "membershipStatus", m.version as "membershipVersion",
			       w.status as "workspaceStatus", t.status as "tenantStatus",
			       case when m.membership_type = 'BUYER' then 'BUYER' else coalesce((
			           select string_agg(r.code, ',')
			           from tenant_management.membership_role_definition a
			           join tenant_management.role_definition r on r.id = a.role_id
			           where a.membership_id = m.id and r.tenant_id is null and r.status = 'ACTIVE'
			       ), '') end as "fixedRoles"
			from tenant_management.workspace_membership m
			join tenant_management.workspace w on w.id = m.workspace_id and w.tenant_id = m.tenant_id
			join tenant_management.tenant t on t.id = w.tenant_id
			where m.user_id = :userId and t.id = :tenantId and w.id = :workspaceId
			""", nativeQuery = true)
	Optional<MembershipScope> findScope(@Param("userId") UUID userId,
			@Param("tenantId") UUID tenantId, @Param("workspaceId") UUID workspaceId);

	interface MembershipScope {
		UUID getMembershipId();
		String getMembershipType();
		String getMembershipStatus();
		long getMembershipVersion();
		String getWorkspaceStatus();
		String getTenantStatus();
		String getFixedRoles();
	}
	@Query(value = "select m.* from tenant_management.workspace_membership m "
			+ "join tenant_management.workspace w on w.id = m.workspace_id "
			+ "where m.user_id = :userId and lower(w.slug) = :workspaceSlug limit 1",
			nativeQuery = true)
	Optional<WorkspaceMembershipJpaEntity> findForUserAndWorkspaceSlug(@Param("userId") UUID userId,
			@Param("workspaceSlug") String workspaceSlug);
	Optional<WorkspaceMembershipJpaEntity> findByUserIdAndWorkspaceId(UUID userId, UUID workspaceId);
}
