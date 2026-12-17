package com.nexa.api.tenantaccessgovernance.tenantmanagement.application.publicapi;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Central technical incidents contain no Tenant or Workspace references or commercial data. */
public interface InternalServiceIncidents {
    List<Incident> recent(InternalOperatorContext operator);

    Incident open(InternalOperatorContext operator, UUID incidentId, Component component);

    Incident resolve(InternalOperatorContext operator, UUID incidentId);

    enum Component { API, CENTRAL_DATABASE, PROVISIONING }

    enum State { OPEN, RESOLVED }

    record Incident(UUID id, Component component, State state, UUID openedByOperatorId, Instant openedAt,
                    UUID resolvedByOperatorId, Instant resolvedAt) { }
}
