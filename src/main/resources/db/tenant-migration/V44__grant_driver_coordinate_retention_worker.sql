DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexa_driver_coordinate_retention_worker') THEN
        RAISE EXCEPTION 'Dedicated driver-coordinate retention role must be provisioned before Tenant migration V44';
    END IF;
END
$$;

GRANT USAGE ON SCHEMA nexa_platform, logistics TO nexa_driver_coordinate_retention_worker;
GRANT SELECT (singleton, tenant_id, database_identity)
    ON nexa_platform.tenant_business_database_identity TO nexa_driver_coordinate_retention_worker;
GRANT SELECT (tenant_id, workspace_id)
    ON nexa_platform.tenant_workspace_scope_anchor TO nexa_driver_coordinate_retention_worker;
GRANT SELECT (tenant_id, workspace_id, sample_id, expires_at), DELETE
    ON logistics.driver_coordinate TO nexa_driver_coordinate_retention_worker;
-- No coordinate values, insert/update, SECURITY DEFINER purge function, or other business grants.

CREATE POLICY driver_coordinate_retention_expired_only ON logistics.driver_coordinate
    AS RESTRICTIVE FOR DELETE TO nexa_driver_coordinate_retention_worker
    USING (expires_at <= clock_timestamp());
