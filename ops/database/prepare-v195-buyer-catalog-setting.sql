BEGIN;

DO $$
BEGIN
    IF current_user IN ('nexa_migrator', 'nexa_runtime', 'nexa_tenant_database_provisioner')
       OR (SELECT max(version::integer) FROM public.flyway_schema_history WHERE success) IS DISTINCT FROM 194 THEN
        RAISE EXCEPTION 'Prepare V195 from an authorized database session at central schema version 194';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION tenant_management.close_v195_buyer_catalog_tenant_reference()
RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog
AS $$
BEGIN
    IF session_user <> 'nexa_migrator' OR NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = to_regclass('tenant_management.buyer_catalog_setting')
          AND confrelid = to_regclass('tenant_management.tenant')
          AND conname = 'buyer_catalog_setting_tenant_fk'
          AND contype = 'f' AND convalidated
    ) THEN
        RAISE EXCEPTION 'V195 must install the Buyer catalog tenant foreign key before releasing its grant';
    END IF;
    REVOKE REFERENCES (id) ON tenant_management.tenant FROM nexa_migrator;
    REVOKE ALL ON FUNCTION tenant_management.close_v195_buyer_catalog_tenant_reference() FROM nexa_migrator;
END;
$$;

DO $$
BEGIN
    EXECUTE format('ALTER FUNCTION tenant_management.close_v195_buyer_catalog_tenant_reference() OWNER TO %I',
        (SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = 'tenant_management.tenant'::regclass));
END;
$$;

REVOKE ALL ON FUNCTION tenant_management.close_v195_buyer_catalog_tenant_reference()
    FROM PUBLIC, nexa_runtime, nexa_tenant_database_provisioner;
GRANT EXECUTE ON FUNCTION tenant_management.close_v195_buyer_catalog_tenant_reference() TO nexa_migrator;
GRANT REFERENCES (id) ON tenant_management.tenant TO nexa_migrator;

COMMIT;
