-- Prepare the one-shot schema change under the central bootstrap administrator.
BEGIN;
DO $$
BEGIN
    IF to_regclass('tenant_management.membership_role') IS NOT NULL THEN
        RAISE EXCEPTION 'V204 membership role normalization is already installed';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION tenant_management.apply_v204_membership_role_normalization()
RETURNS void LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog AS $body$
BEGIN
    IF session_user <> 'nexa_migrator' OR NOT EXISTS (
        SELECT 1 FROM pg_roles WHERE rolname = current_user AND rolsuper
    ) THEN
        RAISE EXCEPTION 'V204 requires the restricted migrator and central bootstrap administrator';
    END IF;

    LOCK TABLE tenant_management.membership_role_definition IN ACCESS EXCLUSIVE MODE;
    LOCK TABLE tenant_management.workspace_membership, tenant_management.role_definition IN SHARE ROW EXCLUSIVE MODE;

    IF EXISTS (
        SELECT 1
        FROM tenant_management.membership_role_definition a
        JOIN tenant_management.workspace_membership m ON m.id = a.membership_id
        JOIN tenant_management.role_definition r ON r.id = a.role_id
        WHERE (a.tenant_id, a.workspace_id) IS DISTINCT FROM (m.tenant_id, m.workspace_id)
           OR NOT (
                (r.tenant_id IS NULL AND r.workspace_id IS NULL
                 AND r.role_type IN ('SYSTEM_RESERVED', 'SYSTEM_TEMPLATE'))
                OR (r.tenant_id IS NOT NULL AND r.tenant_id = m.tenant_id
                    AND (r.workspace_id IS NULL OR r.workspace_id = m.workspace_id))
           )
    ) THEN
        RAISE EXCEPTION 'V204 found a membership-role assignment with inconsistent scope';
    END IF;

    -- Workspace is unique per Tenant (V84). Both columns are keys, and the
    -- unique index serializes competing Company Owner assignments.
    CREATE TABLE tenant_management.membership_company_owner (
        workspace_id uuid PRIMARY KEY,
        membership_id uuid NOT NULL UNIQUE,
        FOREIGN KEY (workspace_id, membership_id)
            REFERENCES tenant_management.workspace_membership (workspace_id, id) ON DELETE CASCADE
    );
    REVOKE ALL ON tenant_management.membership_company_owner FROM PUBLIC, nexa_runtime;
    ALTER TABLE tenant_management.membership_company_owner ENABLE ROW LEVEL SECURITY;
    ALTER TABLE tenant_management.membership_company_owner FORCE ROW LEVEL SECURITY;
    INSERT INTO tenant_management.membership_company_owner (workspace_id, membership_id)
    SELECT a.workspace_id, a.membership_id
    FROM tenant_management.membership_role_definition a
    WHERE a.role_id = '7b5832ae-264f-38a1-8ee6-334bc641e42b'::uuid;

    ALTER TABLE tenant_management.membership_role_definition RENAME TO membership_role;
    DROP POLICY v102_tenant_workspace_scope ON tenant_management.membership_role;
    ALTER TABLE tenant_management.membership_role DROP COLUMN tenant_id, DROP COLUMN workspace_id;
    ALTER TABLE tenant_management.membership_role
        ADD FOREIGN KEY (membership_id) REFERENCES tenant_management.workspace_membership (id) ON DELETE CASCADE;
    CREATE INDEX ix_membership_role_role ON tenant_management.membership_role (role_id, membership_id);
    REVOKE ALL ON tenant_management.membership_role FROM PUBLIC, nexa_runtime;
    GRANT SELECT, INSERT, DELETE ON tenant_management.membership_role TO nexa_runtime;

    CREATE POLICY membership_role_parent_scope ON tenant_management.membership_role USING (
        EXISTS (
            SELECT 1 FROM tenant_management.workspace_membership m
            WHERE m.id = membership_role.membership_id
              AND m.tenant_id::text = current_setting('app.current_tenant_id', true)
              AND m.workspace_id::text = current_setting('app.current_workspace_id', true)
        )
    );

    CREATE FUNCTION tenant_management.validate_membership_role_scope()
    RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $guard$
    BEGIN
        IF NOT EXISTS (
            SELECT 1
            FROM tenant_management.workspace_membership m
            JOIN tenant_management.role_definition r ON r.id = NEW.role_id
            WHERE m.id = NEW.membership_id AND (
                (r.tenant_id IS NULL AND r.workspace_id IS NULL
                 AND r.role_type IN ('SYSTEM_RESERVED', 'SYSTEM_TEMPLATE'))
                OR (r.tenant_id = m.tenant_id AND (r.workspace_id IS NULL OR r.workspace_id = m.workspace_id))
            )
        ) THEN
            RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Membership and role must have compatible scope';
        END IF;
        RETURN NEW;
    END;
    $guard$;
    REVOKE ALL ON FUNCTION tenant_management.validate_membership_role_scope() FROM PUBLIC;
    CREATE TRIGGER validate_membership_role_scope
        BEFORE INSERT OR UPDATE OF membership_id, role_id ON tenant_management.membership_role
        FOR EACH ROW EXECUTE FUNCTION tenant_management.validate_membership_role_scope();

    -- Scope is part of each root's identity. Moving a root could otherwise
    -- change the scope of an existing assignment without writing the leaf.
    CREATE FUNCTION tenant_management.reject_authorization_root_scope_change()
    RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $immutable$
    BEGIN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Membership and role scopes are immutable';
    END;
    $immutable$;
    REVOKE ALL ON FUNCTION tenant_management.reject_authorization_root_scope_change() FROM PUBLIC;
    CREATE TRIGGER reject_membership_scope_change
        BEFORE UPDATE OF tenant_id, workspace_id ON tenant_management.workspace_membership
        FOR EACH ROW WHEN ((OLD.tenant_id, OLD.workspace_id) IS DISTINCT FROM (NEW.tenant_id, NEW.workspace_id))
        EXECUTE FUNCTION tenant_management.reject_authorization_root_scope_change();
    CREATE TRIGGER reject_role_scope_change
        BEFORE UPDATE OF tenant_id, workspace_id ON tenant_management.role_definition
        FOR EACH ROW WHEN ((OLD.tenant_id, OLD.workspace_id) IS DISTINCT FROM (NEW.tenant_id, NEW.workspace_id))
        EXECUTE FUNCTION tenant_management.reject_authorization_root_scope_change();

    CREATE FUNCTION tenant_management.sync_membership_company_owner()
    RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $sync$
    DECLARE
        owner_role constant uuid := '7b5832ae-264f-38a1-8ee6-334bc641e42b'::uuid;
    BEGIN
        IF TG_OP <> 'INSERT' AND OLD.role_id = owner_role THEN
            DELETE FROM tenant_management.membership_company_owner WHERE membership_id = OLD.membership_id;
        END IF;
        IF TG_OP <> 'DELETE' AND NEW.role_id = owner_role THEN
            INSERT INTO tenant_management.membership_company_owner (workspace_id, membership_id)
            SELECT m.workspace_id, m.id FROM tenant_management.workspace_membership m WHERE m.id = NEW.membership_id;
        END IF;
        RETURN NULL;
    END;
    $sync$;
    REVOKE ALL ON FUNCTION tenant_management.sync_membership_company_owner() FROM PUBLIC, nexa_runtime;
    CREATE TRIGGER sync_membership_company_owner
        AFTER INSERT OR UPDATE OF membership_id, role_id OR DELETE ON tenant_management.membership_role
        FOR EACH ROW EXECUTE FUNCTION tenant_management.sync_membership_company_owner();

    -- Reconstruct the scoped SQL interface. DELETE is automatically updatable
    -- under caller RLS. Legacy inserts verify their supplied scope explicitly.
    CREATE VIEW tenant_management.membership_role_definition WITH (security_invoker = true) AS
        SELECT a.membership_id,
               (SELECT m.tenant_id FROM tenant_management.workspace_membership m WHERE m.id = a.membership_id) AS tenant_id,
               (SELECT m.workspace_id FROM tenant_management.workspace_membership m WHERE m.id = a.membership_id) AS workspace_id,
               a.role_id, a.assigned_by_membership_id, a.assigned_at
        FROM tenant_management.membership_role a;
    REVOKE ALL ON tenant_management.membership_role_definition FROM PUBLIC, nexa_runtime;
    GRANT SELECT, INSERT, DELETE ON tenant_management.membership_role_definition TO nexa_runtime;
    ALTER VIEW tenant_management.membership_role_definition ALTER COLUMN assigned_at SET DEFAULT current_timestamp;
    CREATE FUNCTION tenant_management.insert_scoped_membership_role()
    RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $insert$
    BEGIN
        IF NOT EXISTS (
            SELECT 1 FROM tenant_management.workspace_membership m
            WHERE m.id = NEW.membership_id AND m.tenant_id = NEW.tenant_id AND m.workspace_id = NEW.workspace_id
        ) THEN
            RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Membership does not belong to the supplied scope';
        END IF;
        INSERT INTO tenant_management.membership_role (membership_id, role_id, assigned_by_membership_id, assigned_at)
        VALUES (NEW.membership_id, NEW.role_id, NEW.assigned_by_membership_id, NEW.assigned_at)
        ON CONFLICT (membership_id, role_id) DO NOTHING;
        IF NOT FOUND THEN RETURN NULL; END IF;
        RETURN NEW;
    END;
    $insert$;
    REVOKE ALL ON FUNCTION tenant_management.insert_scoped_membership_role() FROM PUBLIC;
    CREATE TRIGGER insert_scoped_membership_role
        INSTEAD OF INSERT ON tenant_management.membership_role_definition
        FOR EACH ROW EXECUTE FUNCTION tenant_management.insert_scoped_membership_role();
    REVOKE EXECUTE ON FUNCTION tenant_management.apply_v204_membership_role_normalization() FROM nexa_migrator;
END;
$body$;
REVOKE ALL ON FUNCTION tenant_management.apply_v204_membership_role_normalization() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenant_management.apply_v204_membership_role_normalization() TO nexa_migrator;
COMMIT;
