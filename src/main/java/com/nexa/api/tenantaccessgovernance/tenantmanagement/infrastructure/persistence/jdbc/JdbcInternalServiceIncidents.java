package com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jdbc;

import com.nexa.api.shared.application.error.ApiResourceNotFoundException;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.exception.ConcurrencyConflictException;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalOperatorContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalServiceIncidents;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "nexa.jdbc", name = "adapters-enabled", havingValue = "true", matchIfMissing = true)
public final class JdbcInternalServiceIncidents implements InternalServiceIncidents {
    private static final String FIELDS = "id, component, opened_by_operator_id, opened_at, resolved_by_operator_id, resolved_at";
    private static final RowMapper<Incident> INCIDENT = (rows, index) -> {
        var resolvedAt = rows.getObject("resolved_at", OffsetDateTime.class);
        return new Incident(rows.getObject("id", UUID.class), Component.valueOf(rows.getString("component")),
                resolvedAt == null ? State.OPEN : State.RESOLVED, rows.getObject("opened_by_operator_id", UUID.class),
                rows.getObject("opened_at", OffsetDateTime.class).toInstant(),
                rows.getObject("resolved_by_operator_id", UUID.class), resolvedAt == null ? null : resolvedAt.toInstant());
    };
    private final InternalOperatorJdbcOperations database;

    public JdbcInternalServiceIncidents(InternalOperatorJdbcOperations database) {
        this.database = database;
    }

    @Override
    public List<Incident> recent(InternalOperatorContext operator) {
        return database.readOnly(jdbc -> {
            setOperator(jdbc, operator);
            return jdbc.query("SELECT " + FIELDS + " FROM tenant_management.internal_service_incident "
                    + "ORDER BY (resolved_at IS NULL) DESC, opened_at DESC, id LIMIT 50", INCIDENT);
        });
    }

    @Override
    public Incident open(InternalOperatorContext operator, UUID incidentId, Component component) {
        if (incidentId == null || component == null) throw new IllegalArgumentException("Incident ID and component are required");
        return database.readWrite(jdbc -> {
            UUID actor = setOperator(jdbc, operator);
            jdbc.update("""
                    INSERT INTO tenant_management.internal_service_incident (id, component, opened_by_operator_id)
                    VALUES (?, ?, ?) ON CONFLICT DO NOTHING
                    """, incidentId, component.name(), actor);
            // Read in a separate statement so a concurrent committed insert is visible after the uniqueness check.
            return find(jdbc, incidentId).stream().filter(existing ->
                    actor.equals(existing.openedByOperatorId()) && component == existing.component()).findFirst()
                    .orElseThrow(ConcurrencyConflictException::new);
        });
    }

    @Override
    public Incident resolve(InternalOperatorContext operator, UUID incidentId) {
        return database.readWrite(jdbc -> {
            UUID actor = setOperator(jdbc, operator);
            jdbc.update("""
                    UPDATE tenant_management.internal_service_incident
                    SET resolved_at = greatest(clock_timestamp(), opened_at), resolved_by_operator_id = ?
                    WHERE id = ? AND resolved_at IS NULL
                    """, actor, incidentId);
            return find(jdbc, incidentId).stream().findFirst()
                    .orElseThrow(() -> new ApiResourceNotFoundException("internal-service-incident"));
        });
    }

    private static List<Incident> find(JdbcTemplate jdbc, UUID incidentId) {
        return jdbc.query("SELECT " + FIELDS + " FROM tenant_management.internal_service_incident WHERE id = ?", INCIDENT, incidentId);
    }

    private static UUID setOperator(JdbcTemplate jdbc, InternalOperatorContext operator) {
        if (operator == null || operator.operatorId() == null) throw new AccessDeniedException("An internal operator is required");
        UUID actor = operator.operatorId();
        jdbc.queryForObject("SELECT set_config('app.current_internal_operator_id', ?, true)", String.class, actor.toString());
        return actor;
    }
}
