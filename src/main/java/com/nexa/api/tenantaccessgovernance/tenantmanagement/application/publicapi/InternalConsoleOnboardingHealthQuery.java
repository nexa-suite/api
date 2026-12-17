package com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi;

import java.util.List;
import java.util.UUID;
import java.time.Instant;

/** Read-only onboarding and Tenant binding health for an authenticated internal operator. */
public interface InternalConsoleOnboardingHealthQuery {
	List<InternalConsoleOnboardingHealth> listRecent(UUID internalOperatorId, int limit);

	ProvisioningSummary summarizeProvisioning(UUID internalOperatorId);

	OperationsSummary summarizeOperations(UUID internalOperatorId);

	record ProvisioningSummary(Instant observedAt, long total, long pending, long processing, long ready,
			long attention) { }

	record OperationsSummary(Instant observedAt, Instant incidentWindowStart, DatabaseBindingTotals databases,
			ServiceIncidentTotals incidents) { }

	record DatabaseBindingTotals(long total, long ready, long provisioning, long suspended, long failed) { }

	record ServiceIncidentTotals(long open, long openedInWindow, long resolvedInWindow) { }
}
