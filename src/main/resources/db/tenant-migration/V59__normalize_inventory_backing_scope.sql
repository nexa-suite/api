-- Backing lines belong to their backing, and warehouse positions to their line.
-- Keep quantity snapshots and enforce matching SKU and warehouse scope.
ALTER TABLE warehouse.inventory_backing NO FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.inventory_backing_line NO FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.inventory_backing_position NO FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.warehouse NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku NO FORCE ROW LEVEL SECURITY;

ALTER TABLE warehouse.inventory_backing_line RENAME TO inventory_backing_line_record;
ALTER TABLE warehouse.inventory_backing_position RENAME TO inventory_backing_position_record;
DROP POLICY warehouse_inventory_backing_line_tenant_workspace_scope ON warehouse.inventory_backing_line_record;
DROP POLICY warehouse_inventory_backing_position_tenant_workspace_scope ON warehouse.inventory_backing_position_record;
ALTER TABLE warehouse.inventory_backing_position_record DROP CONSTRAINT fk_inventory_backing_position_line;

ALTER TABLE warehouse.inventory_backing_line_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (backing_id) REFERENCES warehouse.inventory_backing (id) ON DELETE CASCADE,
    ADD FOREIGN KEY (sku_id) REFERENCES catalog_management.sellable_sku (id),
    ADD UNIQUE (backing_id, sku_id);
ALTER TABLE warehouse.inventory_backing_position_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (backing_line_id) REFERENCES warehouse.inventory_backing_line_record (id) ON DELETE CASCADE,
    ADD FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id),
    ADD UNIQUE (backing_line_id, warehouse_id);
CREATE INDEX ix_inventory_backing_line_sku_v59 ON warehouse.inventory_backing_line_record (sku_id, backing_id);

CREATE POLICY inventory_backing_line_parent_scope ON warehouse.inventory_backing_line_record USING (
    EXISTS (SELECT 1 FROM warehouse.inventory_backing b WHERE b.id=inventory_backing_line_record.backing_id
        AND b.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND b.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE POLICY inventory_backing_position_parent_scope ON warehouse.inventory_backing_position_record USING (
    EXISTS (SELECT 1 FROM warehouse.inventory_backing_line_record l WHERE l.id=inventory_backing_position_record.backing_line_id)
);

CREATE FUNCTION warehouse.validate_inventory_backing_line_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM warehouse.inventory_backing b
        JOIN catalog_management.sellable_sku s ON s.id=NEW.sku_id
            AND (s.tenant_id,s.workspace_id)=(b.tenant_id,b.workspace_id)
        WHERE b.id=NEW.backing_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Backing line and SKU must share a Workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_inventory_backing_line_scope BEFORE INSERT OR UPDATE OF backing_id, sku_id
    ON warehouse.inventory_backing_line_record FOR EACH ROW EXECUTE FUNCTION warehouse.validate_inventory_backing_line_scope();

CREATE FUNCTION warehouse.validate_inventory_backing_position_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM warehouse.inventory_backing_line_record l
        JOIN warehouse.inventory_backing b ON b.id=l.backing_id
        JOIN warehouse.warehouse w ON w.id=NEW.warehouse_id
            AND (w.tenant_id,w.workspace_id)=(b.tenant_id,b.workspace_id)
        WHERE l.id=NEW.backing_line_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Backing position and warehouse must share a Workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_inventory_backing_position_scope BEFORE INSERT OR UPDATE OF backing_line_id, warehouse_id
    ON warehouse.inventory_backing_position_record FOR EACH ROW EXECUTE FUNCTION warehouse.validate_inventory_backing_position_scope();

CREATE FUNCTION warehouse.reject_inventory_backing_parent_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Backing identity and parent scope are immutable';
END;
$$;
CREATE TRIGGER keep_inventory_backing_scope BEFORE UPDATE OF id, tenant_id, workspace_id ON warehouse.inventory_backing
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION warehouse.reject_inventory_backing_parent_move();
CREATE TRIGGER keep_inventory_backing_line_parent BEFORE UPDATE OF id, backing_id ON warehouse.inventory_backing_line_record
    FOR EACH ROW WHEN ((OLD.id,OLD.backing_id) IS DISTINCT FROM (NEW.id,NEW.backing_id))
    EXECUTE FUNCTION warehouse.reject_inventory_backing_parent_move();
CREATE TRIGGER keep_backing_warehouse_scope BEFORE UPDATE OF id, tenant_id, workspace_id ON warehouse.warehouse
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION warehouse.reject_inventory_backing_parent_move();

CREATE VIEW warehouse.inventory_backing_line WITH (security_invoker=true) AS
SELECT l.id,
       (SELECT b.tenant_id FROM warehouse.inventory_backing b WHERE b.id=l.backing_id) tenant_id,
       (SELECT b.workspace_id FROM warehouse.inventory_backing b WHERE b.id=l.backing_id) workspace_id,
       l.backing_id,l.sku_id,l.catalog_item_id,l.requested_quantity,l.backed_quantity,l.unit,l.created_at
FROM warehouse.inventory_backing_line_record l;
ALTER VIEW warehouse.inventory_backing_line ALTER COLUMN backed_quantity SET DEFAULT 0;
CREATE VIEW warehouse.inventory_backing_position WITH (security_invoker=true) AS
SELECT p.id,
       (SELECT b.tenant_id FROM warehouse.inventory_backing_line_record l JOIN warehouse.inventory_backing b ON b.id=l.backing_id WHERE l.id=p.backing_line_id) tenant_id,
       (SELECT b.workspace_id FROM warehouse.inventory_backing_line_record l JOIN warehouse.inventory_backing b ON b.id=l.backing_id WHERE l.id=p.backing_line_id) workspace_id,
       p.backing_line_id,p.warehouse_id,p.quantity,p.created_at
FROM warehouse.inventory_backing_position_record p;

CREATE FUNCTION warehouse.insert_scoped_inventory_backing_line()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM warehouse.inventory_backing b
        WHERE (b.id,b.tenant_id,b.workspace_id)=(NEW.backing_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Backing line does not match its parent scope';
    END IF;
    INSERT INTO warehouse.inventory_backing_line_record
        (id,backing_id,sku_id,catalog_item_id,requested_quantity,backed_quantity,unit,created_at)
    VALUES (NEW.id,NEW.backing_id,NEW.sku_id,NEW.catalog_item_id,NEW.requested_quantity,NEW.backed_quantity,NEW.unit,NEW.created_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_inventory_backing_line INSTEAD OF INSERT ON warehouse.inventory_backing_line
    FOR EACH ROW EXECUTE FUNCTION warehouse.insert_scoped_inventory_backing_line();

CREATE FUNCTION warehouse.insert_scoped_inventory_backing_position()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM warehouse.inventory_backing_line_record l
        JOIN warehouse.inventory_backing b ON b.id=l.backing_id
        WHERE (l.id,b.tenant_id,b.workspace_id)=(NEW.backing_line_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Backing position does not match its parent scope';
    END IF;
    INSERT INTO warehouse.inventory_backing_position_record (id,backing_line_id,warehouse_id,quantity,created_at)
    VALUES (NEW.id,NEW.backing_line_id,NEW.warehouse_id,NEW.quantity,NEW.created_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_inventory_backing_position INSTEAD OF INSERT ON warehouse.inventory_backing_position
    FOR EACH ROW EXECUTE FUNCTION warehouse.insert_scoped_inventory_backing_position();

REVOKE ALL ON FUNCTION warehouse.validate_inventory_backing_line_scope(), warehouse.validate_inventory_backing_position_scope(),
    warehouse.reject_inventory_backing_parent_move(), warehouse.insert_scoped_inventory_backing_line(),
    warehouse.insert_scoped_inventory_backing_position() FROM PUBLIC;
REVOKE ALL ON warehouse.inventory_backing_line,warehouse.inventory_backing_position FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON warehouse.inventory_backing_line,warehouse.inventory_backing_position TO nexa_runtime;
ALTER TABLE warehouse.inventory_backing_line_record FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.inventory_backing_position_record FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.inventory_backing FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.warehouse FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku FORCE ROW LEVEL SECURITY;
