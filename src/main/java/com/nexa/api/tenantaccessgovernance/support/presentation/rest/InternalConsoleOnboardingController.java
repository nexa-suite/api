package com.nexa.api.tenantaccessgovernance.support.presentation.rest;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalOperatorContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalConsoleOnboardingHealth;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalConsoleOnboardingHealthQuery;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Bounded onboarding health for authenticated internal operators; no contact or locator data. */
@RestController
@ConditionalOnProperty(prefix = "nexa.jdbc", name = "adapters-enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping("/api/v1/internal/console")
@Tag(name = "Internal onboarding console")
public final class InternalConsoleOnboardingController {
	private final InternalConsoleOnboardingHealthQuery onboarding;

	public InternalConsoleOnboardingController(InternalConsoleOnboardingHealthQuery onboarding) {
		this.onboarding = onboarding;
	}

	@GetMapping("/onboarding")
	@Operation(operationId = "listInternalOnboardingHealth")
	public List<InternalConsoleOnboardingHealth> list(
			@AuthenticationPrincipal InternalOperatorContext operator,
			@RequestParam(defaultValue = "50") int limit) {
		return onboarding.listRecent(operator.operatorId(), limit);
	}

	@GetMapping("/onboarding-summary")
	@Operation(operationId = "getInternalOnboardingSummary",
			summary = "Count technical provisioning tasks across the central registry")
	public ResponseEntity<InternalConsoleOnboardingHealthQuery.ProvisioningSummary> summary(
			@AuthenticationPrincipal InternalOperatorContext operator) {
		return ResponseEntity.ok().cacheControl(CacheControl.noStore())
				.body(onboarding.summarizeProvisioning(operator.operatorId()));
	}

	@GetMapping("/operations-summary")
	@Operation(operationId = "getInternalOperationsSummary",
			summary = "Summarize Tenant database bindings and technical service incidents",
			description = "Returns counts from the central registry and service incident log. Registry states do not probe Tenant databases. The incident window is the previous 720 hours.")
	public ResponseEntity<InternalConsoleOnboardingHealthQuery.OperationsSummary> operationsSummary(
			@AuthenticationPrincipal InternalOperatorContext operator) {
		return ResponseEntity.ok().cacheControl(CacheControl.noStore())
				.body(onboarding.summarizeOperations(operator.operatorId()));
	}
}
