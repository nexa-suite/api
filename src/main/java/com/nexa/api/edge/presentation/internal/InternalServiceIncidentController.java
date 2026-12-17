package com.nexa.api.edge.presentation.internal;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalOperatorContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalServiceIncidents;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalServiceIncidents.Component;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi.InternalServiceIncidents.Incident;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(prefix = "nexa.jdbc", name = "adapters-enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping("/api/v1/internal/console/service-incidents")
@Tag(name = "Internal runtime console")
public final class InternalServiceIncidentController {
    private final InternalServiceIncidents incidents;

    public InternalServiceIncidentController(InternalServiceIncidents incidents) {
        this.incidents = incidents;
    }

    @GetMapping
    @Operation(operationId = "listInternalServiceIncidents", summary = "List up to 50 technical incidents, open first")
    public ResponseEntity<List<Incident>> list(@AuthenticationPrincipal InternalOperatorContext operator) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(incidents.recent(operator));
    }

    @PostMapping
    @Operation(operationId = "openInternalServiceIncident", summary = "Open or replay a technical incident",
            description = "Supply a fresh ID for an incident. Reuse the same ID and component to retry as the same operator.")
    @ApiResponse(responseCode = "200", description = "Incident recorded or existing incident returned")
    @ApiResponse(responseCode = "409", description = "An incident is already open for the component or the supplied ID conflicts")
    public ResponseEntity<Incident> open(@AuthenticationPrincipal InternalOperatorContext operator,
            @Valid @RequestBody OpenServiceIncident body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(incidents.open(operator, body.id(), body.component()));
    }

    @PostMapping("/{incidentId}/resolution")
    @Operation(operationId = "resolveInternalServiceIncident", summary = "Resolve a technical incident once")
    @ApiResponse(responseCode = "200", description = "Incident resolved or existing resolution returned")
    @ApiResponse(responseCode = "404", description = "Incident not found")
    public ResponseEntity<Incident> resolve(@AuthenticationPrincipal InternalOperatorContext operator,
            @PathVariable UUID incidentId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(incidents.resolve(operator, incidentId));
    }

    public record OpenServiceIncident(@NotNull UUID id, @NotNull Component component) { }
}
