-- Separate technical tenant administration from business access through the prepared authorization-owner helper.
DO $$
DECLARE
    helper oid := to_regprocedure('tenant_management.apply_v197_technical_tenant_administration()');
BEGIN
    IF current_user <> 'nexa_migrator' OR session_user <> current_user
        OR helper IS NULL
        OR NOT EXISTS (
            SELECT 1 FROM pg_proc
             WHERE oid = helper AND prosecdef AND proconfig @> ARRAY['search_path=pg_catalog']
               AND proowner = (SELECT relowner FROM pg_class
                   WHERE oid = 'tenant_management.role_definition'::regclass)
        )
        OR NOT has_function_privilege(current_user, helper, 'EXECUTE') THEN
        RAISE EXCEPTION 'V197 requires its prepared one-shot technical tenant administration helper';
    END IF;
END;
$$;

SELECT tenant_management.apply_v197_technical_tenant_administration();

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_proc AS proc
         CROSS JOIN LATERAL aclexplode(coalesce(proc.proacl, acldefault('f', proc.proowner))) AS acl
         WHERE proc.oid = 'tenant_management.apply_v197_technical_tenant_administration()'::regprocedure
           AND acl.grantee <> proc.proowner
    ) THEN
        RAISE EXCEPTION 'V197 helper retained a non-owner ACL';
    END IF;
END;
$$;
