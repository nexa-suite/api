-- A variant's family determines its Workspace and Tenant.
-- Preserve workspace-wide variant codes in their own key relation.
ALTER TABLE catalog_management.product_variant NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product_family NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku NO FORCE ROW LEVEL SECURITY;

ALTER TABLE catalog_management.product_variant RENAME TO product_variant_record;
ALTER TABLE catalog_management.sellable_sku DROP CONSTRAINT fk_sellable_sku_variant,
    DROP CONSTRAINT fk_sellable_sku_variant_family_scope;
DROP POLICY v102_tenant_workspace_scope ON catalog_management.product_variant_record;

CREATE TABLE catalog_management.product_variant_code_key (
    variant_id uuid PRIMARY KEY REFERENCES catalog_management.product_variant_record (id) ON DELETE CASCADE,
    workspace_id uuid NOT NULL REFERENCES nexa_platform.tenant_workspace_scope_anchor (workspace_id),
    variant_code varchar(80) NOT NULL,
    UNIQUE (workspace_id, variant_code)
);
INSERT INTO catalog_management.product_variant_code_key (variant_id, workspace_id, variant_code)
SELECT id, workspace_id, variant_code FROM catalog_management.product_variant_record;

ALTER TABLE catalog_management.product_variant_record DROP COLUMN tenant_id,
    DROP COLUMN workspace_id, DROP COLUMN variant_code,
    ADD FOREIGN KEY (family_id) REFERENCES catalog_management.product_family (id),
    ADD UNIQUE (family_id, id),
    ADD FOREIGN KEY (id) REFERENCES catalog_management.product_variant_code_key (variant_id)
        DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE catalog_management.sellable_sku
    ADD CONSTRAINT fk_sellable_sku_variant_family_scope FOREIGN KEY (family_id, variant_id)
        REFERENCES catalog_management.product_variant_record (family_id, id);
CREATE INDEX ix_product_variant_family_v58 ON catalog_management.product_variant_record (family_id, id);

CREATE POLICY product_variant_family_scope ON catalog_management.product_variant_record USING (
    EXISTS (
        SELECT 1 FROM catalog_management.product_family f
        WHERE f.id = product_variant_record.family_id
          AND f.tenant_id::text = current_setting('app.current_tenant_id', true)
          AND f.workspace_id::text = current_setting('app.current_workspace_id', true)
    )
);
ALTER TABLE catalog_management.product_variant_code_key ENABLE ROW LEVEL SECURITY;
CREATE POLICY product_variant_code_scope ON catalog_management.product_variant_code_key USING (
    EXISTS (SELECT 1 FROM catalog_management.product_variant_record v WHERE v.id = product_variant_code_key.variant_id)
);
CREATE FUNCTION catalog_management.validate_variant_code_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM catalog_management.product_variant_record v
        JOIN catalog_management.product_family f ON f.id = v.family_id
        WHERE v.id = NEW.variant_id AND f.workspace_id = NEW.workspace_id
    ) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Variant code does not share the family Workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_variant_code_scope BEFORE INSERT OR UPDATE OF variant_id, workspace_id
    ON catalog_management.product_variant_code_key
    FOR EACH ROW EXECUTE FUNCTION catalog_management.validate_variant_code_scope();

-- Keep the derived scope and the workspace-wide key stable after creation.
CREATE FUNCTION catalog_management.reject_variant_parent_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Catalog variant parent identity and family scope are immutable';
END;
$$;
CREATE TRIGGER keep_variant_parent BEFORE UPDATE OF id, family_id ON catalog_management.product_variant_record
    FOR EACH ROW WHEN ((OLD.id, OLD.family_id) IS DISTINCT FROM (NEW.id, NEW.family_id))
    EXECUTE FUNCTION catalog_management.reject_variant_parent_move();
CREATE TRIGGER keep_variant_family_scope BEFORE UPDATE OF id, tenant_id, workspace_id ON catalog_management.product_family
    FOR EACH ROW WHEN ((OLD.id, OLD.tenant_id, OLD.workspace_id) IS DISTINCT FROM (NEW.id, NEW.tenant_id, NEW.workspace_id))
    EXECUTE FUNCTION catalog_management.reject_variant_parent_move();

CREATE VIEW catalog_management.product_variant WITH (security_invoker=true) AS
SELECT v.id,
       (SELECT f.tenant_id FROM catalog_management.product_family f WHERE f.id=v.family_id) tenant_id,
       (SELECT f.workspace_id FROM catalog_management.product_family f WHERE f.id=v.family_id) workspace_id,
       v.family_id,
       (SELECT k.variant_code FROM catalog_management.product_variant_code_key k WHERE k.variant_id=v.id) variant_code,
       v.name, v.description, v.status, v.version, v.created_at, v.updated_at
FROM catalog_management.product_variant_record v;
ALTER VIEW catalog_management.product_variant ALTER COLUMN status SET DEFAULT 'ACTIVE';
ALTER VIEW catalog_management.product_variant ALTER COLUMN version SET DEFAULT 0;

CREATE FUNCTION catalog_management.insert_scoped_product_variant()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM catalog_management.product_family f
        WHERE (f.id,f.tenant_id,f.workspace_id)=(NEW.family_id,NEW.tenant_id,NEW.workspace_id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Variant does not share the family scope';
    END IF;
    INSERT INTO catalog_management.product_variant_record (id,family_id,name,description,status,version,created_at,updated_at)
    VALUES (NEW.id,NEW.family_id,NEW.name,NEW.description,NEW.status,NEW.version,NEW.created_at,NEW.updated_at);
    INSERT INTO catalog_management.product_variant_code_key (variant_id,workspace_id,variant_code)
    VALUES (NEW.id,NEW.workspace_id,NEW.variant_code);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_product_variant INSTEAD OF INSERT ON catalog_management.product_variant
    FOR EACH ROW EXECUTE FUNCTION catalog_management.insert_scoped_product_variant();

REVOKE ALL ON FUNCTION catalog_management.validate_variant_code_scope(),
    catalog_management.reject_variant_parent_move(), catalog_management.insert_scoped_product_variant() FROM PUBLIC;
REVOKE ALL ON catalog_management.product_variant_code_key FROM PUBLIC;
GRANT SELECT, INSERT ON catalog_management.product_variant_code_key TO nexa_runtime;
REVOKE ALL ON catalog_management.product_variant FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE ON catalog_management.product_variant TO nexa_runtime;
ALTER TABLE catalog_management.product_variant_record FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product_variant_code_key FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product_family FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku FORCE ROW LEVEL SECURITY;
