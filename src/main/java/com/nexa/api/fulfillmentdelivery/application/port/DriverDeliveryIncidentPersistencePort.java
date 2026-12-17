package com.nexa.api.fulfillmentdelivery.application.port;

import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryIncidentModels.DispatchIncidentSummary;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryIncidentModels.EvidenceRequest;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryIncidentModels.IncidentRequest;
import com.nexa.api.fulfillmentdelivery.application.model.DriverDeliveryIncidentModels.IncidentView;

import java.util.List;
import java.util.UUID;

/** BC-06 persistence boundary for append-only Driver incidents and their scoped summary. */
public interface DriverDeliveryIncidentPersistencePort {
    List<DispatchIncidentSummary> listTypedForDelivery(UUID tenantId, UUID workspaceId, UUID deliveryId);

    IncidentView recordIncident(IncidentRequest request);

    /** Acquires the command lock and returns an exact replay when one already exists. */
    IncidentView findEvidenceReplay(EvidenceRequest request);

    IncidentView appendEvidence(EvidenceRequest request);
}
