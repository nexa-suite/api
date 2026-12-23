-- Commitment lines derive scope from their owning commitment. Keep quantity,
-- immutable price snapshots and SKU scope validation.
ALTER TABLE sales.commercial_commitment_line NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.commercial_commitment NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku NO FORCE ROW LEVEL SECURITY;

ALTER TABLE sales.commercial_commitment_line RENAME TO commercial_commitment_line_record;
DROP POLICY commercial_commitment_line_scope ON sales.commercial_commitment_line_record;
ALTER TABLE sales.commercial_commitment_line_record
    DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (commitment_id) REFERENCES sales.commercial_commitment(id),
    ADD FOREIGN KEY (sku_id) REFERENCES catalog_management.sellable_sku(id),
    ADD CONSTRAINT uq_commercial_commitment_line UNIQUE (commitment_id,sku_id);
CREATE INDEX ix_commercial_commitment_line_sku ON sales.commercial_commitment_line_record (sku_id,commitment_id);

CREATE POLICY commercial_commitment_line_parent_scope ON sales.commercial_commitment_line_record USING (
    EXISTS (SELECT 1 FROM sales.commercial_commitment c WHERE c.id=commercial_commitment_line_record.commitment_id
        AND c.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND c.workspace_id::text=current_setting('app.current_workspace_id',true))
);

CREATE FUNCTION sales.validate_commitment_line_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM sales.commercial_commitment c
        JOIN catalog_management.sellable_sku s ON s.id=NEW.sku_id
            AND (s.tenant_id,s.workspace_id)=(c.tenant_id,c.workspace_id)
        WHERE c.id=NEW.commitment_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Commitment line and SKU must share a Workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_commitment_line_scope BEFORE INSERT OR UPDATE OF commitment_id,sku_id
    ON sales.commercial_commitment_line_record FOR EACH ROW EXECUTE FUNCTION sales.validate_commitment_line_scope();

CREATE FUNCTION sales.reject_commitment_parent_scope_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Commitment or SKU identity and scope are immutable';
END;
$$;
CREATE TRIGGER keep_commitment_line_parent_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON sales.commercial_commitment
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION sales.reject_commitment_parent_scope_move();
CREATE TRIGGER keep_commitment_line_sku_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON catalog_management.sellable_sku
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION sales.reject_commitment_parent_scope_move();

CREATE VIEW sales.commercial_commitment_line WITH (security_invoker=true) AS
SELECT l.id,
    (SELECT c.tenant_id FROM sales.commercial_commitment c WHERE c.id=l.commitment_id) tenant_id,
    (SELECT c.workspace_id FROM sales.commercial_commitment c WHERE c.id=l.commitment_id) workspace_id,
    l.commitment_id,l.purchase_request_line_id,l.sku_id,l.sku_code_snapshot,l.quantity,
    l.unit,l.currency,l.created_at,l.unit_price_amount
FROM sales.commercial_commitment_line_record l;
ALTER VIEW sales.commercial_commitment_line ALTER COLUMN unit_price_amount SET DEFAULT 0;
CREATE FUNCTION sales.insert_scoped_commitment_line()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM sales.commercial_commitment c
        WHERE (c.id,c.tenant_id,c.workspace_id)=(NEW.commitment_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Commitment line must match its parent scope';
    END IF;
    INSERT INTO sales.commercial_commitment_line_record
        (id,commitment_id,purchase_request_line_id,sku_id,sku_code_snapshot,quantity,unit,currency,created_at,unit_price_amount)
    VALUES (NEW.id,NEW.commitment_id,NEW.purchase_request_line_id,NEW.sku_id,NEW.sku_code_snapshot,
        NEW.quantity,NEW.unit,NEW.currency,NEW.created_at,NEW.unit_price_amount);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_commitment_line INSTEAD OF INSERT ON sales.commercial_commitment_line
    FOR EACH ROW EXECUTE FUNCTION sales.insert_scoped_commitment_line();
REVOKE ALL ON FUNCTION sales.validate_commitment_line_scope(), sales.reject_commitment_parent_scope_move(),
    sales.insert_scoped_commitment_line() FROM PUBLIC;
REVOKE ALL ON sales.commercial_commitment_line FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON sales.commercial_commitment_line TO nexa_runtime;
ALTER TABLE sales.commercial_commitment_line_record FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.commercial_commitment FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku FORCE ROW LEVEL SECURITY;
