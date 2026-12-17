DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexa_business_documents_worker')
        OR NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexa_business_traceability_worker') THEN
        RAISE EXCEPTION 'Tenant V49 requires the documents and traceability worker roles';
    END IF;

    -- BC-11 traceability worker inserts audit.event with ON CONFLICT (id) DO NOTHING.
    EXECUTE 'GRANT SELECT (id) ON TABLE audit.event TO nexa_business_traceability_worker';

    -- Delivery-backed POD document requests and PDF generation read sealed POD metadata,
    -- delivery destination snapshots, and delivery temperature evidence within RLS scope.
    EXECUTE 'GRANT SELECT (sealed_at, delivery_id) ON TABLE logistics.proof_of_delivery TO nexa_business_documents_worker';
    EXECUTE 'GRANT SELECT (destination_snapshot) ON TABLE logistics.delivery TO nexa_business_documents_worker';
    EXECUTE 'GRANT SELECT (id, tenant_id, workspace_id, delivery_id, status, temperature_celsius, unit, recorded_at) ON TABLE logistics.temperature_evidence TO nexa_business_documents_worker';
    EXECUTE 'GRANT SELECT (id, tenant_id, workspace_id, delivery_id, status, temperature_celsius, unit, recorded_at) ON TABLE logistics.temperature_evidence TO nexa_business_traceability_worker';
END
$$;
