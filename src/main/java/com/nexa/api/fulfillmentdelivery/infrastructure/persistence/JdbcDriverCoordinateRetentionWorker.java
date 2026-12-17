package com.nexa.api.fulfillmentdelivery.infrastructure.persistence;

import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorker;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Objects;
import java.util.UUID;

/** Idempotent, bounded retention work; scope and transaction are installed by the worker router. */
public final class JdbcDriverCoordinateRetentionWorker implements DriverCoordinateRetentionWorker {
    private final JdbcTemplate jdbc;

    public JdbcDriverCoordinateRetentionWorker(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    @Override
    public int purgeExpiredCoordinates(UUID tenantId, UUID workspaceId, int limit) {
        Objects.requireNonNull(tenantId, "Tenant scope is required");
        Objects.requireNonNull(workspaceId, "Workspace scope is required");
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Retention batch must be between 1 and 1000");
        return jdbc.update("DELETE FROM logistics.driver_coordinate coordinate "
                + "WHERE coordinate.tenant_id=? AND coordinate.workspace_id=? AND coordinate.expires_at<=clock_timestamp() "
                + "AND coordinate.sample_id IN (SELECT sample_id FROM logistics.driver_coordinate "
                + "WHERE tenant_id=? AND workspace_id=? AND expires_at<=clock_timestamp() "
                + "ORDER BY expires_at,sample_id LIMIT ?)", tenantId, workspaceId, tenantId, workspaceId, limit);
    }
}
