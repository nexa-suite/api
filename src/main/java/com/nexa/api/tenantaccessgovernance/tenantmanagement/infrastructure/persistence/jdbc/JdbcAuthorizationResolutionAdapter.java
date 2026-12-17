package com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jdbc;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.AuthorizationResolutionPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.AuthorizationResolutionRequest;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.access.EffectiveAuthorization;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.PermissionKey;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.access.RoleDefinition;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.access.RoleDefinitionStatus;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.access.RoleDefinitionType;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.identity.RoleDefinitionId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.TenantId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.UserId;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.WorkspaceId;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Resolves the persisted canonical RoleDefinition authority on every access-context build. */
@Component
@Profile("!test")
@ConditionalOnProperty(prefix = "nexa.tenant.roles", name = "persistence-enabled", havingValue = "true", matchIfMissing = true)
public final class JdbcAuthorizationResolutionAdapter implements AuthorizationResolutionPort {
	private final JdbcTemplate jdbc;

	public JdbcAuthorizationResolutionAdapter(JdbcTemplate jdbc) { this.jdbc = jdbc; }

	@Override
	public EffectiveAuthorization resolve(AuthorizationResolutionRequest request) {
		UUID membershipId = request.membershipId().value();
		UUID tenantId = request.tenantId().value();
		UUID workspaceId = request.workspaceId().value();
		return jdbc.query("""
				select r.id, r.tenant_id, r.workspace_id, r.role_type, r.code, r.name, r.description,
				       r.status, r.created_by_membership_id, r.created_at, r.updated_at, r.version,
				       coalesce(array_agg(rp.permission_key) filter (where rp.permission_key is not null),
				                array[]::varchar[]),
				       coalesce(auth.authorization_version, 0) as authorization_version,
				       coalesce(buyer_catalog.enabled, true) as buyer_catalog_published
				from tenant_management.membership_role_definition a
				join tenant_management.role_definition r on r.id = a.role_id
				left join tenant_management.role_permission rp on rp.role_id = r.id
				       and not exists (
				           select 1 from tenant_management.disabled_role_tool d
				           where r.tenant_id is null and d.tenant_id=a.tenant_id and d.workspace_id=a.workspace_id
				             and d.role_code=r.code and d.permission_key=case
				                 when rp.permission_key='catalog.promotion.read' then 'catalog.read'
				                 else rp.permission_key end)
				left join tenant_management.membership_authorization_state auth
				       on auth.membership_id = a.membership_id and auth.tenant_id = a.tenant_id
				       and auth.workspace_id = a.workspace_id
				left join tenant_management.buyer_catalog_setting buyer_catalog
				       on buyer_catalog.tenant_id = a.tenant_id and ?
				where a.membership_id = ? and a.tenant_id = ? and a.workspace_id = ? and r.status = 'ACTIVE'
				group by r.id, auth.authorization_version, buyer_catalog.enabled
				""", rs -> {
			var definitions = new ArrayList<RoleDefinition>();
			long version = 0;
			boolean buyerCatalogPublished = true;
			while (rs.next()) {
				definitions.add(restore(rs));
				version = rs.getLong("authorization_version");
				buyerCatalogPublished = rs.getBoolean("buyer_catalog_published");
			}
			return EffectiveAuthorization.canonical(definitions, version).restrictBuyerCatalog(buyerCatalogPublished);
		}, "BUYER".equals(request.membershipType()), membershipId, tenantId, workspaceId);
	}

	private static RoleDefinition restore(ResultSet rs) throws SQLException {
		UUID tenant = uuid(rs.getObject(2));
		UUID workspace = uuid(rs.getObject(3));
		UUID createdBy = uuid(rs.getObject(9));
		return RoleDefinition.restore(new RoleDefinitionId(rs.getObject(1, UUID.class)), tenant == null ? null : new TenantId(tenant.toString()),
				workspace == null ? null : new WorkspaceId(workspace.toString()), RoleDefinitionType.valueOf(rs.getString(4)), rs.getString(5),
				rs.getString(6), rs.getString(7), permissions(rs.getArray(13)), RoleDefinitionStatus.valueOf(rs.getString(8)),
				createdBy == null ? null : new UserId(createdBy.toString()), rs.getTimestamp(10).toInstant(), rs.getTimestamp(11).toInstant(), rs.getLong(12));
	}

	private static Set<PermissionKey> permissions(Array array) throws SQLException {
		if (array == null) return Set.of();
		Object value = array.getArray();
		if (!(value instanceof String[] codes)) return Set.of();
		return Arrays.stream(codes).map(PermissionKey::fromCodeOrNull).filter(java.util.Objects::nonNull).collect(Collectors.toUnmodifiableSet());
	}
	private static UUID uuid(Object value) { return value instanceof UUID uuid ? uuid : value == null ? null : UUID.fromString(value.toString()); }
}
