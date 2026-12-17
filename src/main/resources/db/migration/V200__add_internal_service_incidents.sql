CREATE TABLE tenant_management.internal_service_incident (
    id uuid PRIMARY KEY,
    component varchar(24) NOT NULL CHECK (component IN ('API', 'CENTRAL_DATABASE', 'PROVISIONING')),
    opened_by_operator_id uuid NOT NULL,
    opened_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    resolved_by_operator_id uuid,
    resolved_at timestamptz,
    CHECK ((resolved_by_operator_id IS NULL) = (resolved_at IS NULL)),
    CHECK (resolved_at IS NULL OR resolved_at >= opened_at)
);

CREATE UNIQUE INDEX uq_internal_open_incident_component
    ON tenant_management.internal_service_incident (component) WHERE resolved_at IS NULL;
CREATE INDEX ix_internal_incident_recency
    ON tenant_management.internal_service_incident ((resolved_at IS NULL) DESC, opened_at DESC, id);

REVOKE ALL ON tenant_management.internal_service_incident FROM PUBLIC, nexa_runtime, nexa_internal_operator_login;
GRANT SELECT, INSERT (id, component, opened_by_operator_id),
    UPDATE (resolved_by_operator_id, resolved_at) ON tenant_management.internal_service_incident TO nexa_internal_operator;

ALTER TABLE tenant_management.internal_service_incident ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_management.internal_service_incident FORCE ROW LEVEL SECURITY;

CREATE POLICY internal_incident_verified_operator ON tenant_management.internal_service_incident
    TO nexa_internal_operator
    USING (current_setting('app.current_internal_operator_id', true) ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$')
    WITH CHECK (current_setting('app.current_internal_operator_id', true) ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$');

CREATE POLICY internal_incident_open_actor ON tenant_management.internal_service_incident
    AS RESTRICTIVE FOR INSERT TO nexa_internal_operator
    WITH CHECK (opened_by_operator_id::text = current_setting('app.current_internal_operator_id', true));

CREATE POLICY internal_incident_resolution_actor ON tenant_management.internal_service_incident
    AS RESTRICTIVE FOR UPDATE TO nexa_internal_operator
    USING (resolved_at IS NULL)
    WITH CHECK (resolved_by_operator_id::text = current_setting('app.current_internal_operator_id', true));
