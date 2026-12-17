package com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jdbc;

import com.nexa.api.shared.application.error.ApiResourceNotFoundException;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionUseCase.Assignment;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.out.SalesSupervisionStore;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@Profile("!test")
public class JdbcSalesSupervisionStore implements SalesSupervisionStore {
    private static final String SCOPED_BINDING = """
            tenant_id=? and workspace_id=? and sales_membership_id=?
            """;
    private static final String ACTIVE_MEMBER = """
            m.status='ACTIVE' and m.membership_type='INTERNAL' and u.status='ACTIVE'
            and exists (select 1 from tenant_management.membership_role_definition a
                join tenant_management.role_definition r on r.id=a.role_id
                where a.membership_id=m.id and a.tenant_id=w.tenant_id and a.workspace_id=w.id
                  and r.tenant_id is null and r.workspace_id is null and r.status='ACTIVE' and r.code=%s)
            """;
    private static final String LIST = """
            with active_bindings as (
                select s.sales_membership_id, s.bom_membership_id, seller.display_name,
                    (sm.version=s.sales_membership_version and bm.version=s.bom_membership_version
                     and exists (select 1 from tenant_management.workspace_membership m
                         join iam.user_account u on u.id=m.user_id
                         where m.id=sm.id and %s)
                     and exists (select 1 from tenant_management.workspace_membership m
                         join iam.user_account u on u.id=m.user_id
                         where m.id=bm.id and %s)) as active
                from tenant_management.workspace_sales_supervision s
                join tenant_management.workspace w on w.id=s.workspace_id and w.tenant_id=s.tenant_id
                join tenant_management.tenant t on t.id=w.tenant_id
                join tenant_management.workspace_membership sm on sm.id=s.sales_membership_id and sm.workspace_id=w.id
                join tenant_management.workspace_membership bm on bm.id=s.bom_membership_id and bm.workspace_id=w.id
                join iam.user_account seller on seller.id=sm.user_id
                where s.tenant_id=? and s.workspace_id=? and w.status='ACTIVE' and t.status='ACTIVE'
            )
            select sales_membership_id, bom_membership_id, display_name, active from active_bindings
            """.formatted(ACTIVE_MEMBER.formatted("'sales'"), ACTIVE_MEMBER.formatted("'business_operations_manager'"));

    private final JdbcTemplate jdbc;

    public JdbcSalesSupervisionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Assignment> list(CurrentAccessContext context, UUID bom) {
        String filter = bom == null ? "" : " where active and bom_membership_id=?";
        Object[] scope = bom == null ? new Object[] { context.tenantId().value(), context.workspaceId().value() }
                : new Object[] { context.tenantId().value(), context.workspaceId().value(), bom };
        return jdbc.query(LIST + filter + " order by display_name, sales_membership_id",
                (rs, row) -> new Assignment(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3), rs.getBoolean(4)), scope);
    }

    @Override
    public void lockWorkspace(CurrentAccessContext context) {
        var locked = jdbc.query("""
                select w.id from tenant_management.workspace w
                join tenant_management.tenant t on t.id=w.tenant_id
                where w.tenant_id=? and w.id=? and w.status='ACTIVE' and t.status='ACTIVE'
                for update of w
                """, (rs, row) -> rs.getObject(1, UUID.class), context.tenantId().value(), context.workspaceId().value());
        if (locked.isEmpty()) throw new ApiResourceNotFoundException("workspace");
    }

    @Override
    public Optional<Membership> activeMember(CurrentAccessContext context, UUID member, String role) {
        return jdbc.query("""
                select m.user_id, m.version from tenant_management.workspace_membership m
                join tenant_management.workspace w on w.id=m.workspace_id
                join iam.user_account u on u.id=m.user_id
                where w.tenant_id=? and w.id=? and m.id=? and
                """ + ACTIVE_MEMBER.formatted("?"), (rs, row) -> new Membership(rs.getObject(1, UUID.class), rs.getLong(2)),
                context.tenantId().value(), context.workspaceId().value(), member, role).stream().findFirst();
    }

    @Override
    public Optional<Binding> binding(CurrentAccessContext context, UUID sales) {
        return jdbc.query("""
                select bom_membership_id, sales_membership_version, bom_membership_version
                from tenant_management.workspace_sales_supervision where
                """ + SCOPED_BINDING,
                (rs, row) -> new Binding(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3)),
                context.tenantId().value(), context.workspaceId().value(), sales).stream().findFirst();
    }

    @Override
    public void save(CurrentAccessContext context, UUID sales, Binding binding) {
        jdbc.update("""
                insert into tenant_management.workspace_sales_supervision
                    (tenant_id, workspace_id, sales_membership_id, bom_membership_id, sales_membership_version, bom_membership_version)
                values (?, ?, ?, ?, ?, ?)
                on conflict (tenant_id, workspace_id, sales_membership_id) do update set
                    bom_membership_id=excluded.bom_membership_id,
                    sales_membership_version=excluded.sales_membership_version,
                    bom_membership_version=excluded.bom_membership_version
                """, context.tenantId().value(), context.workspaceId().value(), sales, binding.bom(),
                binding.salesVersion(), binding.bomVersion());
    }

    @Override
    public void delete(CurrentAccessContext context, UUID sales) {
        jdbc.update("delete from tenant_management.workspace_sales_supervision where " + SCOPED_BINDING,
                context.tenantId().value(), context.workspaceId().value(), sales);
    }
}
