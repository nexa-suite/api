package com.nexa.api.tenantaccessgovernance.tenantmanagement.infrastructure.persistence.jdbc;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalConsoleOnboardingHealth;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalConsoleOnboardingHealthQuery;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.TenantBusinessDatabaseProvisioningStatus;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.TenantBusinessDatabaseProvisioningStatusQuery;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.security.access.AccessDeniedException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.UUID;

/** Central read adapter for a bounded, non-sensitive onboarding health projection. */
@Component
@ConditionalOnProperty(prefix = "nexa.jdbc", name = "adapters-enabled", havingValue = "true", matchIfMissing = true)
public final class JdbcInternalConsoleOnboardingHealthQuery implements InternalConsoleOnboardingHealthQuery {
	private final InternalOperatorJdbcOperations operatorDatabase;
	private final TenantBusinessDatabaseProvisioningStatusQuery provisioning;

	public JdbcInternalConsoleOnboardingHealthQuery(InternalOperatorJdbcOperations operatorDatabase,
			TenantBusinessDatabaseProvisioningStatusQuery provisioning) {
		this.operatorDatabase = Objects.requireNonNull(operatorDatabase);
		this.provisioning = Objects.requireNonNull(provisioning);
	}

	@Override
	public List<InternalConsoleOnboardingHealth> listRecent(UUID internalOperatorId, int limit) {
		requireOperator(internalOperatorId);
		int boundedLimit = Math.max(1, Math.min(100, limit));
		List<RegistrationStatus> registrations = operatorDatabase.readOnly(jdbc -> {
			jdbc.queryForObject("select set_config('app.current_internal_operator_id', ?, true)",
					String.class, internalOperatorId.toString());
			return jdbc.query("select id,status,tenant_id,workspace_id,updated_at "
					+ "from tenant_management.organization_registration "
					+ "order by updated_at desc,id limit ?", registrationMapper(), boundedLimit);
		});

		List<TenantBusinessDatabaseProvisioningStatus> taskStatuses = provisioning.listRecent(internalOperatorId, boundedLimit);
		Map<WorkspaceKey, TenantBusinessDatabaseProvisioningStatus> byWorkspace = new HashMap<>();
		for (TenantBusinessDatabaseProvisioningStatus task : taskStatuses) {
			byWorkspace.put(new WorkspaceKey(task.tenantId(), task.workspaceId()), task);
		}

		List<InternalConsoleOnboardingHealth> health = new ArrayList<>();
		Set<WorkspaceKey> registrationWorkspaces = new HashSet<>();
		for (RegistrationStatus registration : registrations) {
			TenantBusinessDatabaseProvisioningStatus task = registration.tenantId() == null
					|| registration.workspaceId() == null
				? null
				: byWorkspace.get(new WorkspaceKey(registration.tenantId(), registration.workspaceId()));
			if (task != null) registrationWorkspaces.add(new WorkspaceKey(task.tenantId(), task.workspaceId()));
			Instant updatedAt = task != null && task.updatedAt().isAfter(registration.updatedAt())
				? task.updatedAt() : registration.updatedAt();
			health.add(new InternalConsoleOnboardingHealth(registration.id(), registration.status(),
				registration.tenantId(), registration.workspaceId(),
				task == null ? null : task.status(), task == null ? null : task.attemptCount(),
				task == null ? null : task.registryLifecycleState(), updatedAt));
		}
		for (TenantBusinessDatabaseProvisioningStatus task : taskStatuses) {
			WorkspaceKey workspace = new WorkspaceKey(task.tenantId(), task.workspaceId());
			if (registrationWorkspaces.add(workspace)) {
				health.add(new InternalConsoleOnboardingHealth(null, null, task.tenantId(), task.workspaceId(),
					task.status(), task.attemptCount(), task.registryLifecycleState(), task.updatedAt()));
			}
		}
		return health.stream()
			.sorted(Comparator.comparing(InternalConsoleOnboardingHealth::updatedAt).reversed()
				.thenComparing(row -> row.tenantId() == null ? "" : row.tenantId().toString())
				.thenComparing(row -> row.workspaceId() == null ? "" : row.workspaceId().toString()))
			.limit(boundedLimit)
			.toList();
	}

	@Override
	public ProvisioningSummary summarizeProvisioning(UUID internalOperatorId) {
		requireOperator(internalOperatorId);
		return operatorDatabase.readOnly(jdbc -> {
			jdbc.queryForObject("select set_config('app.current_internal_operator_id', ?, true)",
					String.class, internalOperatorId.toString());
			return jdbc.queryForObject("""
					select statement_timestamp() as observed_at,
					       count(task.status) as total,
					       count(task.status) filter (where task.status='PENDING') as pending,
					       count(task.status) filter (where task.status='LEASED') as processing,
					       count(task.status) filter (where task.status='READY' and binding.lifecycle_state='READY') as ready,
					       count(task.status) filter (where task.status='FAILED'
					           or (task.status='READY' and binding.lifecycle_state is distinct from 'READY')) as attention
					from tenant_management.tenant_business_database_provisioning_task task
					left join tenant_management.tenant_business_database_binding binding on binding.tenant_id=task.tenant_id
					""", (rs, row) -> new ProvisioningSummary(rs.getTimestamp("observed_at").toInstant(),
					rs.getLong("total"), rs.getLong("pending"), rs.getLong("processing"),
					rs.getLong("ready"), rs.getLong("attention")));
		});
	}

	@Override
	public OperationsSummary summarizeOperations(UUID internalOperatorId) {
		requireOperator(internalOperatorId);
		return operatorDatabase.readOnly(jdbc -> {
			jdbc.queryForObject("select set_config('app.current_internal_operator_id', ?, true)",
					String.class, internalOperatorId.toString());
			return jdbc.queryForObject("""
					with observation as (
					    select statement_timestamp() as observed_at,
					           statement_timestamp() - interval '720 hours' as window_start
					), database_counts as (
					    select count(lifecycle_state) as database_total,
					           count(lifecycle_state) filter (where lifecycle_state='READY') as database_ready,
					           count(lifecycle_state) filter (where lifecycle_state='PROVISIONING') as database_provisioning,
					           count(lifecycle_state) filter (where lifecycle_state='SUSPENDED') as database_suspended,
					           count(lifecycle_state) filter (where lifecycle_state='FAILED') as database_failed
					    from tenant_management.tenant_business_database_binding
					), incident_counts as (
					    select count(*) filter (where resolved_at is null) as incident_open,
					           count(*) filter (where opened_at between window_start and observed_at) as incident_opened,
					           count(*) filter (where resolved_at between window_start and observed_at) as incident_resolved
					    from tenant_management.internal_service_incident cross join observation
					)
					select observation.*, database_counts.*, incident_counts.*
					from observation cross join database_counts cross join incident_counts
					""", (rs, row) -> new OperationsSummary(
					rs.getTimestamp("observed_at").toInstant(), rs.getTimestamp("window_start").toInstant(),
					new DatabaseBindingTotals(rs.getLong("database_total"), rs.getLong("database_ready"),
							rs.getLong("database_provisioning"), rs.getLong("database_suspended"), rs.getLong("database_failed")),
					new ServiceIncidentTotals(rs.getLong("incident_open"), rs.getLong("incident_opened"),
							rs.getLong("incident_resolved"))));
		});
	}

	private static void requireOperator(UUID internalOperatorId) {
		if (internalOperatorId == null) {
			throw new AccessDeniedException("An authenticated internal operator is required.");
		}
	}

	private static RowMapper<RegistrationStatus> registrationMapper() {
		return (rs, row) -> mapRegistration(rs);
	}

	private static RegistrationStatus mapRegistration(ResultSet rs) throws SQLException {
		return new RegistrationStatus(rs.getObject("id", UUID.class), rs.getString("status"),
			rs.getObject("tenant_id", UUID.class), rs.getObject("workspace_id", UUID.class),
			rs.getTimestamp("updated_at").toInstant());
	}

	private record WorkspaceKey(UUID tenantId, UUID workspaceId) { }
	private record RegistrationStatus(UUID id, String status, UUID tenantId, UUID workspaceId, Instant updatedAt) { }
}
