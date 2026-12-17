BEGIN;

DO $$
BEGIN
    IF current_user IN ('nexa_runtime','nexa_migrator','nexa_tenant_database_provisioner')
       OR (SELECT max(version::integer) FROM public.flyway_schema_history WHERE success) IS DISTINCT FROM 192 THEN
        RAISE EXCEPTION 'Prepare V193 from an authorized database session at central schema version 192';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION tenant_management.apply_v193_dispatch_driver_roles()
RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    dispatch_id constant uuid := '06361daa-5a61-3cd2-b3fe-f44adbefdaf5';
    driver_id constant uuid := 'a247b78f-250a-35dd-923a-72ede120df5d';
BEGIN
    IF session_user <> 'nexa_migrator' OR EXISTS (
        SELECT 1 FROM tenant_management.role_definition
        WHERE tenant_id IS NULL AND code IN ('dispatch','driver')
    ) THEN
        RAISE EXCEPTION 'V193 requires unused system role codes for Dispatch and Driver';
    END IF;

    INSERT INTO tenant_management.role_definition
        (id,code,name,description,role_type,status,created_at,updated_at,version)
    VALUES
        (dispatch_id,'dispatch','Dispatch','Coordinate delivery and assign drivers','SYSTEM_TEMPLATE','ACTIVE',now(),now(),0),
        (driver_id,'driver','Driver','Execute assigned mobile delivery work','SYSTEM_TEMPLATE','ACTIVE',now(),now(),0);

    INSERT INTO tenant_management.role_permission (role_id,permission_key)
    SELECT dispatch_id, unnest(ARRAY[
        'warehouse.read','fulfillment.read','logistics.read','dispatch.read','dispatch.assign',
        'dispatch.schedule','dispatch.reprogram','dispatch.complete','logistics.analytics.read','document.read','notification.read'
    ])
    UNION ALL
    SELECT driver_id, unnest(ARRAY[
        'dispatch.read','dispatch.start_route','dispatch.temperature','dispatch.incident',
        'document.read','document.upload','notification.read'
    ]);
    REVOKE ALL ON FUNCTION tenant_management.apply_v193_dispatch_driver_roles() FROM nexa_migrator;
END;
$$;

DO $$
BEGIN
    EXECUTE format('ALTER FUNCTION tenant_management.apply_v193_dispatch_driver_roles() OWNER TO %I',
        (SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = 'tenant_management.role_definition'::regclass));
END;
$$;
REVOKE ALL ON FUNCTION tenant_management.apply_v193_dispatch_driver_roles()
    FROM PUBLIC, nexa_runtime, nexa_tenant_database_provisioner;
GRANT EXECUTE ON FUNCTION tenant_management.apply_v193_dispatch_driver_roles() TO nexa_migrator;

COMMIT;
