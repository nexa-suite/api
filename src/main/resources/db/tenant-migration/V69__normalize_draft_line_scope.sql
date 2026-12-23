-- Draft lines inherit their owning draft scope; preserve all price and availability snapshots.
ALTER TABLE sales.manual_sales_order_draft NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.purchase_request_draft NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.manual_sales_order_draft_line NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.purchase_request_draft_line NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product_family NO FORCE ROW LEVEL SECURITY;

CREATE FUNCTION sales.reject_draft_scope_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Draft identity and owning scope are immutable';
END;
$$;

ALTER TABLE sales.manual_sales_order_draft_line RENAME TO manual_sales_order_draft_line_record;
DROP POLICY manual_sales_order_draft_line_tenant_workspace_scope ON sales.manual_sales_order_draft_line_record;
ALTER TABLE sales.manual_sales_order_draft_line_record
    DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (draft_id) REFERENCES sales.manual_sales_order_draft(id) ON DELETE CASCADE,
    ADD FOREIGN KEY (sku_id) REFERENCES catalog_management.sellable_sku(id),
    ADD FOREIGN KEY (product_family_id) REFERENCES catalog_management.product_family(id);
CREATE INDEX ix_manual_sales_order_draft_line_scope_sku ON sales.manual_sales_order_draft_line_record (sku_id,draft_id);
CREATE POLICY manual_sales_order_draft_line_parent_scope ON sales.manual_sales_order_draft_line_record USING (
    EXISTS (SELECT 1 FROM sales.manual_sales_order_draft d WHERE d.id=manual_sales_order_draft_line_record.draft_id
        AND d.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND d.workspace_id::text=current_setting('app.current_workspace_id',true))
);

CREATE FUNCTION sales.validate_manual_sales_order_draft_line_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM sales.manual_sales_order_draft d
        JOIN catalog_management.sellable_sku s ON s.id=NEW.sku_id
            AND (s.tenant_id,s.workspace_id)=(d.tenant_id,d.workspace_id)
        JOIN catalog_management.product_family f ON f.id=NEW.product_family_id
            AND (f.tenant_id,f.workspace_id)=(d.tenant_id,d.workspace_id)
        WHERE d.id=NEW.draft_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Draft line and catalog references must share a Workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_manual_sales_order_draft_line_scope BEFORE INSERT OR UPDATE OF draft_id,sku_id,product_family_id
    ON sales.manual_sales_order_draft_line_record FOR EACH ROW EXECUTE FUNCTION sales.validate_manual_sales_order_draft_line_scope();
CREATE TRIGGER keep_manual_sales_order_draft_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON sales.manual_sales_order_draft
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION sales.reject_draft_scope_move();

CREATE VIEW sales.manual_sales_order_draft_line WITH (security_invoker=true) AS
SELECT l.id,
    (SELECT d.tenant_id FROM sales.manual_sales_order_draft d WHERE d.id=l.draft_id) tenant_id,
    (SELECT d.workspace_id FROM sales.manual_sales_order_draft d WHERE d.id=l.draft_id) workspace_id,
    l.draft_id,l.sku_id,l.catalog_item_id,l.product_family_id,l.product_family_code_snapshot,l.product_family_name_snapshot,l.sku_code_snapshot,
    l.presentation_snapshot,l.unit_of_measure,l.quantity,l.base_unit_price,l.effective_unit_price,l.discount_amount,l.currency,l.availability_status,l.promotion_references,l.notes,l.created_at,l.updated_at
FROM sales.manual_sales_order_draft_line_record l;
ALTER VIEW sales.manual_sales_order_draft_line ALTER COLUMN discount_amount SET DEFAULT 0;
ALTER VIEW sales.manual_sales_order_draft_line ALTER COLUMN promotion_references SET DEFAULT '[]'::jsonb;

CREATE FUNCTION sales.insert_scoped_manual_sales_order_draft_line()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM sales.manual_sales_order_draft d
        WHERE (d.id,d.tenant_id,d.workspace_id)=(NEW.draft_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Draft line must match its parent scope';
    END IF;
    INSERT INTO sales.manual_sales_order_draft_line_record
        (id,draft_id,sku_id,catalog_item_id,product_family_id,product_family_code_snapshot,product_family_name_snapshot,sku_code_snapshot,
         presentation_snapshot,unit_of_measure,quantity,base_unit_price,effective_unit_price,discount_amount,currency,availability_status,promotion_references,notes,created_at,updated_at)
    VALUES (NEW.id,NEW.draft_id,NEW.sku_id,NEW.catalog_item_id,NEW.product_family_id,NEW.product_family_code_snapshot,NEW.product_family_name_snapshot,NEW.sku_code_snapshot,
        NEW.presentation_snapshot,NEW.unit_of_measure,NEW.quantity,NEW.base_unit_price,NEW.effective_unit_price,NEW.discount_amount,NEW.currency,NEW.availability_status,NEW.promotion_references,NEW.notes,NEW.created_at,NEW.updated_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_manual_sales_order_draft_line INSTEAD OF INSERT ON sales.manual_sales_order_draft_line
    FOR EACH ROW EXECUTE FUNCTION sales.insert_scoped_manual_sales_order_draft_line();
REVOKE ALL ON FUNCTION sales.validate_manual_sales_order_draft_line_scope(), sales.insert_scoped_manual_sales_order_draft_line() FROM PUBLIC;
REVOKE ALL ON sales.manual_sales_order_draft_line FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON sales.manual_sales_order_draft_line TO nexa_runtime;
ALTER TABLE sales.manual_sales_order_draft_line_record FORCE ROW LEVEL SECURITY;

ALTER TABLE sales.purchase_request_draft_line RENAME TO purchase_request_draft_line_record;
DROP POLICY purchase_request_draft_line_scope ON sales.purchase_request_draft_line_record;
ALTER TABLE sales.purchase_request_draft_line_record
    DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (draft_id) REFERENCES sales.purchase_request_draft(id) ON DELETE CASCADE,
    ADD FOREIGN KEY (sku_id) REFERENCES catalog_management.sellable_sku(id);
CREATE INDEX ix_purchase_request_draft_line_sku ON sales.purchase_request_draft_line_record (sku_id,draft_id);
CREATE POLICY purchase_request_draft_line_parent_scope ON sales.purchase_request_draft_line_record USING (
    EXISTS (SELECT 1 FROM sales.purchase_request_draft d WHERE d.id=purchase_request_draft_line_record.draft_id
        AND d.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND d.workspace_id::text=current_setting('app.current_workspace_id',true))
);

CREATE FUNCTION sales.validate_purchase_request_draft_line_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM sales.purchase_request_draft d
        JOIN catalog_management.sellable_sku s ON s.id=NEW.sku_id
            AND (s.tenant_id,s.workspace_id)=(d.tenant_id,d.workspace_id)
        WHERE d.id=NEW.draft_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Draft line and catalog references must share a Workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_purchase_request_draft_line_scope BEFORE INSERT OR UPDATE OF draft_id,sku_id
    ON sales.purchase_request_draft_line_record FOR EACH ROW EXECUTE FUNCTION sales.validate_purchase_request_draft_line_scope();
CREATE TRIGGER keep_purchase_request_draft_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON sales.purchase_request_draft
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION sales.reject_draft_scope_move();

CREATE VIEW sales.purchase_request_draft_line WITH (security_invoker=true) AS
SELECT l.id,
    (SELECT d.tenant_id FROM sales.purchase_request_draft d WHERE d.id=l.draft_id) tenant_id,
    (SELECT d.workspace_id FROM sales.purchase_request_draft d WHERE d.id=l.draft_id) workspace_id,
    l.draft_id,l.sku_id,l.sku_code_snapshot,l.presentation_snapshot,l.quantity,l.unit,l.base_unit_price,
    l.effective_unit_price,l.discount_amount,l.currency,l.promotion_references,l.notes,l.created_at,l.updated_at
FROM sales.purchase_request_draft_line_record l;
ALTER VIEW sales.purchase_request_draft_line ALTER COLUMN discount_amount SET DEFAULT 0;
ALTER VIEW sales.purchase_request_draft_line ALTER COLUMN promotion_references SET DEFAULT '[]'::jsonb;

CREATE FUNCTION sales.insert_scoped_purchase_request_draft_line()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM sales.purchase_request_draft d
        WHERE (d.id,d.tenant_id,d.workspace_id)=(NEW.draft_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Draft line must match its parent scope';
    END IF;
    INSERT INTO sales.purchase_request_draft_line_record
        (id,draft_id,sku_id,sku_code_snapshot,presentation_snapshot,quantity,unit,base_unit_price,
         effective_unit_price,discount_amount,currency,promotion_references,notes,created_at,updated_at)
    VALUES (NEW.id,NEW.draft_id,NEW.sku_id,NEW.sku_code_snapshot,NEW.presentation_snapshot,NEW.quantity,NEW.unit,NEW.base_unit_price,
        NEW.effective_unit_price,NEW.discount_amount,NEW.currency,NEW.promotion_references,NEW.notes,NEW.created_at,NEW.updated_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_purchase_request_draft_line INSTEAD OF INSERT ON sales.purchase_request_draft_line
    FOR EACH ROW EXECUTE FUNCTION sales.insert_scoped_purchase_request_draft_line();
REVOKE ALL ON FUNCTION sales.validate_purchase_request_draft_line_scope(), sales.insert_scoped_purchase_request_draft_line() FROM PUBLIC;
REVOKE ALL ON sales.purchase_request_draft_line FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON sales.purchase_request_draft_line TO nexa_runtime;
ALTER TABLE sales.purchase_request_draft_line_record FORCE ROW LEVEL SECURITY;
REVOKE ALL ON FUNCTION sales.reject_draft_scope_move() FROM PUBLIC;
ALTER TABLE sales.manual_sales_order_draft FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.purchase_request_draft FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product_family FORCE ROW LEVEL SECURITY;
