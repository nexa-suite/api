package com.nexa.api.customerbuyerrelationships.infrastructure.persistence;

import com.nexa.api.customerbuyerrelationships.application.publicapi.CustomerAccountDirectoryQuery;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Returns only account identifier, commercial name and lifecycle state within explicit Tenant scope. */
public final class JdbcCustomerAccountDirectoryQueryAdapter implements CustomerAccountDirectoryQuery {
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_SEARCH_LENGTH = 120;

    private final JdbcTemplate jdbc;

    public JdbcCustomerAccountDirectoryQueryAdapter(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "Tenant JDBC session is required");
    }

    @Override
    public Page list(UUID tenantId, UUID workspaceId, Optional<UUID> salesOwnerMembershipId,
            String search, String status, int page, int size) {
        return queryPage(tenantId, workspaceId, salesOwnerMembershipId.map(List::of).orElse(null),
                search, status, page, size);
    }

    @Override
    public Page listForSalesOwners(UUID tenantId, UUID workspaceId, List<UUID> salesOwnerMembershipIds,
            String search, String status, int page, int size) {
        return queryPage(tenantId, workspaceId, List.copyOf(salesOwnerMembershipIds), search, status, page, size);
    }

    private Page queryPage(UUID tenantId, UUID workspaceId, List<UUID> salesOwners,
            String search, String status, int page, int size) {
        Objects.requireNonNull(tenantId, "Tenant id is required");
        Objects.requireNonNull(workspaceId, "Workspace id is required");
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("Customer Account directory pagination is invalid");
        }

        String normalizedSearch = normalizeSearch(search);
        String normalizedStatus = normalizeStatus(status);
        StringBuilder where = new StringBuilder(" where a.tenant_id=? and a.workspace_id=?");
        List<Object> arguments = new ArrayList<>(List.of(tenantId, workspaceId));
        if (salesOwners != null) {
            where.append(" and a.sales_owner_membership_id=any(?::uuid[])");
            arguments.add(postgresUuidArray(salesOwners));
        }
        if (normalizedSearch != null) {
            where.append(" and lower(a.commercial_name) like ?");
            arguments.add("%" + normalizedSearch.toLowerCase(Locale.ROOT) + "%");
        }
        if (normalizedStatus != null) {
            where.append(" and a.status=?");
            arguments.add(normalizedStatus);
        }

        Long count = jdbc.queryForObject("select count(*) from sales.client_account a" + where,
                Long.class, arguments.toArray());
        List<Object> pageArguments = new ArrayList<>(arguments);
        pageArguments.add(size);
        pageArguments.add((long) page * size);
        List<Entry> items = jdbc.query("select a.id,a.commercial_name,a.status from sales.client_account a" + where
                        + " order by lower(a.commercial_name),a.id limit ? offset ?",
                (rs, row) -> new Entry(rs.getObject("id", UUID.class), rs.getString("commercial_name"),
                        rs.getString("status")), pageArguments.toArray());
        return new Page(items, page, size, count == null ? 0 : count);
    }

    @Override
    public Optional<Entry> find(UUID tenantId, UUID workspaceId, UUID clientAccountId) {
        Objects.requireNonNull(tenantId, "Tenant id is required");
        Objects.requireNonNull(workspaceId, "Workspace id is required");
        Objects.requireNonNull(clientAccountId, "Client Account id is required");
        return jdbc.query("select a.id,a.commercial_name,a.status from sales.client_account a "
                        + "where a.tenant_id=? and a.workspace_id=? and a.id=?",
                (rs, row) -> new Entry(rs.getObject("id", UUID.class), rs.getString("commercial_name"),
                        rs.getString("status")), tenantId, workspaceId, clientAccountId)
                .stream().findFirst();
    }

    @Override
    public Optional<Entry> lockAssigned(UUID tenantId, UUID workspaceId, UUID clientAccountId, UUID salesOwnerMembershipId) {
        return lockAssigned(tenantId, workspaceId, clientAccountId, List.of(salesOwnerMembershipId));
    }

    @Override
    public Optional<Entry> lockAssigned(UUID tenantId, UUID workspaceId, UUID clientAccountId, List<UUID> salesOwnerMembershipIds) {
        return jdbc.query("""
                        select a.id,a.commercial_name,a.status from sales.client_account a
                        where a.tenant_id=? and a.workspace_id=? and a.id=? and a.sales_owner_membership_id=any(?::uuid[])
                        for share
                        """, (rs, row) -> new Entry(rs.getObject("id", UUID.class),
                        rs.getString("commercial_name"), rs.getString("status")),
                tenantId, workspaceId, clientAccountId, postgresUuidArray(salesOwnerMembershipIds)).stream().findFirst();
    }

    private static String postgresUuidArray(List<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",", "{", "}"));
    }

    private static String normalizeSearch(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim();
        if (normalized.length() > MAX_SEARCH_LENGTH) {
            throw new IllegalArgumentException("Customer Account directory search is too long");
        }
        return normalized;
    }

    private static String normalizeStatus(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (!"ACTIVE".equals(normalized) && !"SUSPENDED".equals(normalized)) {
            throw new IllegalArgumentException("Customer Account directory status is invalid");
        }
        return normalized;
    }
}
