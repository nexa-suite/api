-- Prepare a one-shot grant under the authorization-definition owner.
BEGIN;

DO $$
DECLARE
    definitions_owner oid := (SELECT relowner FROM pg_class
        WHERE oid = 'tenant_management.role_definition'::regclass);
    migrator pg_roles%ROWTYPE;
BEGIN
    SELECT * INTO STRICT migrator FROM pg_roles WHERE rolname = 'nexa_migrator';
    IF session_user IN ('nexa_migrator', 'nexa_runtime', 'nexa_tenant_database_provisioner',
                        'nexa_internal_operator', 'nexa_internal_operator_login')
        OR (SELECT max(version::integer) FROM public.flyway_schema_history WHERE success) IS DISTINCT FROM 190
        OR NOT migrator.rolcanlogin OR migrator.rolinherit OR migrator.rolsuper OR migrator.rolcreatedb
        OR migrator.rolcreaterole OR migrator.rolreplication OR migrator.rolbypassrls
        OR EXISTS (SELECT 1 FROM pg_auth_members WHERE member = migrator.oid OR roleid = migrator.oid)
        OR definitions_owner IS DISTINCT FROM (SELECT relowner FROM pg_class
            WHERE oid = 'tenant_management.permission_definition'::regclass)
        OR NOT EXISTS (SELECT 1 FROM pg_roles WHERE oid = definitions_owner AND (rolsuper OR rolbypassrls))
        OR NOT has_table_privilege(definitions_owner, 'tenant_management.role_permission', 'SELECT')
        OR NOT has_table_privilege(definitions_owner, 'tenant_management.role_permission', 'INSERT')
        OR NOT has_schema_privilege(migrator.oid, 'tenant_management', 'USAGE') THEN
        RAISE EXCEPTION 'V191 requires Flyway V190 and the restricted authorization bootstrap roles';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION tenant_management.apply_v191_bom_catalog_promotions()
RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog
AS $function$
DECLARE
    bom_id uuid;
BEGIN
    IF session_user <> 'nexa_migrator'
        OR current_user <> (SELECT pg_get_userbyid(relowner) FROM pg_class
            WHERE oid = 'tenant_management.role_definition'::regclass) THEN
        RAISE EXCEPTION 'V191 requires a direct migrator session under the authorization-definition owner';
    END IF;

    SELECT id INTO STRICT bom_id
      FROM tenant_management.role_definition
     WHERE tenant_id IS NULL AND workspace_id IS NULL
       AND code = 'business_operations_manager' AND role_type = 'SYSTEM_TEMPLATE' AND status = 'ACTIVE';

    IF (SELECT count(*) FROM tenant_management.permission_definition
         WHERE permission_key IN ('catalog.promotion.read', 'catalog.promotion.manage')
           AND permission_group = 'CATALOG' AND reserved) <> 2 THEN
        RAISE EXCEPTION 'V191 requires both reserved catalog promotion permissions';
    END IF;

    INSERT INTO tenant_management.role_permission (role_id, permission_key)
    VALUES (bom_id, 'catalog.promotion.read'), (bom_id, 'catalog.promotion.manage')
    ON CONFLICT (role_id, permission_key) DO NOTHING;

    IF (SELECT count(*) FROM tenant_management.role_permission
         WHERE role_id = bom_id AND permission_key IN ('catalog.promotion.read', 'catalog.promotion.manage')) <> 2 THEN
        RAISE EXCEPTION 'V191 failed to persist both BOM promotion permissions';
    END IF;

    REVOKE ALL ON FUNCTION tenant_management.apply_v191_bom_catalog_promotions() FROM nexa_migrator;
END;
$function$;

DO $$
DECLARE
    helper oid := 'tenant_management.apply_v191_bom_catalog_promotions()'::regprocedure;
    grantee record;
BEGIN
    EXECUTE format('ALTER FUNCTION tenant_management.apply_v191_bom_catalog_promotions() OWNER TO %I',
        (SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = 'tenant_management.role_definition'::regclass));
    FOR grantee IN
        SELECT DISTINCT acl.grantee, role_row.rolname
          FROM pg_proc AS proc
         CROSS JOIN LATERAL aclexplode(coalesce(proc.proacl, acldefault('f', proc.proowner))) AS acl
          LEFT JOIN pg_roles AS role_row ON role_row.oid = acl.grantee
         WHERE proc.oid = helper AND acl.grantee <> proc.proowner
    LOOP
        EXECUTE 'REVOKE ALL ON FUNCTION tenant_management.apply_v191_bom_catalog_promotions() FROM '
            || CASE WHEN grantee.grantee = 0 THEN 'PUBLIC' ELSE quote_ident(grantee.rolname) END;
    END LOOP;
    GRANT EXECUTE ON FUNCTION tenant_management.apply_v191_bom_catalog_promotions() TO nexa_migrator;
END;
$$;

COMMIT;
