-- A SKU determines the scope of every base price. Keep its temporal
-- exclusion constraint, currency, source metadata and cancellation history.
ALTER TABLE catalog_management.sku_price NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku NO FORCE ROW LEVEL SECURITY;

ALTER TABLE catalog_management.sku_price RENAME TO sku_price_record;
DROP POLICY v102_tenant_workspace_scope ON catalog_management.sku_price_record;
ALTER TABLE catalog_management.sku_price_record DROP CONSTRAINT ex_sku_price_no_overlap;
ALTER TABLE catalog_management.sku_price_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (sku_id) REFERENCES catalog_management.sellable_sku (id),
    ADD CONSTRAINT ex_sku_price_no_overlap EXCLUDE USING gist (
        sku_id WITH =, currency WITH =,
        tstzrange(valid_from, COALESCE(valid_until, 'infinity'::timestamptz), '[)') WITH &&
    ) WHERE (cancelled_at IS NULL);
CREATE INDEX ix_sku_price_current_v60 ON catalog_management.sku_price_record (sku_id, valid_from DESC, valid_until);

CREATE POLICY sku_price_parent_scope ON catalog_management.sku_price_record USING (
    EXISTS (SELECT 1 FROM catalog_management.sellable_sku s WHERE s.id=sku_price_record.sku_id
        AND s.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND s.workspace_id::text=current_setting('app.current_workspace_id',true))
);

CREATE VIEW catalog_management.sku_price WITH (security_invoker=true) AS
SELECT p.id,
       (SELECT s.tenant_id FROM catalog_management.sellable_sku s WHERE s.id=p.sku_id) tenant_id,
       (SELECT s.workspace_id FROM catalog_management.sellable_sku s WHERE s.id=p.sku_id) workspace_id,
       p.sku_id,p.amount,p.currency,p.valid_from,p.valid_until,p.source_code,p.source_description,
       p.version,p.created_at,p.cancelled_at
FROM catalog_management.sku_price_record p;
ALTER VIEW catalog_management.sku_price ALTER COLUMN version SET DEFAULT 0;
CREATE FUNCTION catalog_management.insert_scoped_sku_price()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.sellable_sku s
        WHERE (s.id,s.tenant_id,s.workspace_id)=(NEW.sku_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Base price must share the SKU scope';
    END IF;
    INSERT INTO catalog_management.sku_price_record
        (id,sku_id,amount,currency,valid_from,valid_until,source_code,source_description,version,created_at,cancelled_at)
    VALUES (NEW.id,NEW.sku_id,NEW.amount,NEW.currency,NEW.valid_from,NEW.valid_until,NEW.source_code,NEW.source_description,
            NEW.version,NEW.created_at,NEW.cancelled_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_sku_price INSTEAD OF INSERT ON catalog_management.sku_price
    FOR EACH ROW EXECUTE FUNCTION catalog_management.insert_scoped_sku_price();
REVOKE ALL ON FUNCTION catalog_management.insert_scoped_sku_price() FROM PUBLIC;
REVOKE ALL ON catalog_management.sku_price FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON catalog_management.sku_price TO nexa_runtime;
ALTER TABLE catalog_management.sku_price_record FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku FORCE ROW LEVEL SECURITY;
