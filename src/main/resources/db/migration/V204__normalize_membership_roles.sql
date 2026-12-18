DO $$
DECLARE
    helper oid := to_regprocedure('tenant_management.apply_v204_membership_role_normalization()');
BEGIN
    IF current_user <> 'nexa_migrator' OR session_user <> current_user
        OR NOT EXISTS (
            SELECT 1 FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner
            WHERE p.oid = helper AND p.prosecdef AND r.rolsuper AND p.proconfig @> ARRAY['search_path=pg_catalog']
        )
        OR NOT has_function_privilege(current_user, helper, 'EXECUTE') THEN
        RAISE EXCEPTION 'V204 requires its prepared one-shot membership role normalization helper';
    END IF;
END;
$$;

SELECT tenant_management.apply_v204_membership_role_normalization();

DO $$
BEGIN
    IF has_function_privilege(current_user, 'tenant_management.apply_v204_membership_role_normalization()', 'EXECUTE')
       OR has_function_privilege('nexa_runtime', 'tenant_management.sync_membership_company_owner()', 'EXECUTE') THEN
        RAISE EXCEPTION 'V204 retained a runtime or migration helper grant';
    END IF;
END;
$$;
