-- Product owns the scope of historical asset references.
ALTER TABLE catalog_management.product_asset_reference NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product_asset_reference RENAME TO product_asset_reference_record;
DROP POLICY v102_tenant_workspace_scope ON catalog_management.product_asset_reference_record;
ALTER TABLE catalog_management.product_asset_reference_record
    DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (product_id) REFERENCES catalog_management.product(id),
    ADD CONSTRAINT uq_catalog_asset_product_path UNIQUE (product_id,asset_path);
CREATE INDEX ix_catalog_asset_product ON catalog_management.product_asset_reference_record (product_id,sort_order);
CREATE POLICY product_asset_parent_scope ON catalog_management.product_asset_reference_record USING (
    EXISTS (SELECT 1 FROM catalog_management.product p WHERE p.id=product_asset_reference_record.product_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);

CREATE VIEW catalog_management.product_asset_reference WITH (security_invoker=true) AS
SELECT a.id,
    (SELECT p.tenant_id FROM catalog_management.product p WHERE p.id=a.product_id) tenant_id,
    (SELECT p.workspace_id FROM catalog_management.product p WHERE p.id=a.product_id) workspace_id,
    a.product_id,a.asset_path,a.file_name,a.alt_text,a.sort_order
FROM catalog_management.product_asset_reference_record a;
ALTER VIEW catalog_management.product_asset_reference ALTER COLUMN sort_order SET DEFAULT 0;

CREATE FUNCTION catalog_management.insert_scoped_product_asset()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.product p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.product_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Asset reference must share the product scope';
    END IF;
    INSERT INTO catalog_management.product_asset_reference_record
        (id,product_id,asset_path,file_name,alt_text,sort_order)
    VALUES (NEW.id,NEW.product_id,NEW.asset_path,NEW.file_name,NEW.alt_text,NEW.sort_order);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_product_asset INSTEAD OF INSERT ON catalog_management.product_asset_reference
    FOR EACH ROW EXECUTE FUNCTION catalog_management.insert_scoped_product_asset();
REVOKE ALL ON FUNCTION catalog_management.insert_scoped_product_asset() FROM PUBLIC;
REVOKE ALL ON catalog_management.product_asset_reference FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON catalog_management.product_asset_reference TO nexa_runtime;
ALTER TABLE catalog_management.product_asset_reference_record FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product FORCE ROW LEVEL SECURITY;
