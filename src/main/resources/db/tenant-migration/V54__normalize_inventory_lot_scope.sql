-- Warehouse and Workspace are determined by the zone. Keep lot state and
-- warehouse-wide batch keys separate while preserving the scoped SQL interface.
ALTER TABLE warehouse.inventory_lot NO FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.inventory_lot RENAME TO inventory_lot_record;
-- The restricted owner must see existing zones while PostgreSQL validates
-- the replacement FK. These ALTER locks hold until Flyway commits.
ALTER TABLE warehouse.storage_zone NO FORCE ROW LEVEL SECURITY;

CREATE TABLE warehouse.inventory_lot_batch_key (
    lot_id uuid PRIMARY KEY REFERENCES warehouse.inventory_lot_record (id) ON DELETE CASCADE,
    warehouse_id uuid NOT NULL REFERENCES warehouse.warehouse (id),
    catalog_item_id varchar(64) NOT NULL,
    sku_id uuid NOT NULL REFERENCES catalog_management.sellable_sku (id),
    batch_number varchar(80) NOT NULL,
    UNIQUE (warehouse_id, catalog_item_id, batch_number),
    UNIQUE (warehouse_id, sku_id, batch_number)
);
INSERT INTO warehouse.inventory_lot_batch_key (lot_id, warehouse_id, catalog_item_id, sku_id, batch_number)
SELECT id, warehouse_id, catalog_item_id, sku_id, batch_number FROM warehouse.inventory_lot_record;

-- Keep the native FK for existence and its NO ACTION delete semantics. The
-- companion trigger checks the same scope and optional storage location.
CREATE FUNCTION warehouse.require_inventory_lot_reference_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
    row_fields jsonb := to_jsonb(NEW);
    lot uuid := (row_fields ->> TG_ARGV[0])::uuid;
    tenant uuid := (row_fields ->> 'tenant_id')::uuid;
    workspace uuid := (row_fields ->> 'workspace_id')::uuid;
    check_location boolean := TG_ARGV[2]::boolean;
    referenced_warehouse uuid := (row_fields ->> 'warehouse_id')::uuid;
    referenced_zone uuid := (row_fields ->> 'zone_id')::uuid;
BEGIN
    IF lot IS NULL OR tenant IS NULL OR workspace IS NULL
       OR (check_location AND (referenced_warehouse IS NULL OR referenced_zone IS NULL)) THEN
        RETURN NEW; -- Existing foreign keys use MATCH SIMPLE.
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM warehouse.inventory_lot_record l
        JOIN warehouse.storage_zone z ON z.id = l.zone_id
        WHERE l.id = lot AND z.tenant_id = tenant AND z.workspace_id = workspace
          AND (NOT check_location OR (z.warehouse_id = referenced_warehouse AND z.id = referenced_zone))
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', CONSTRAINT = TG_ARGV[1],
            MESSAGE = 'Inventory lot reference does not match its scope and storage location';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION warehouse.require_inventory_lot_reference_scope() FROM PUBLIC;

DO $$
DECLARE
    fk record;
    converted integer := 0;
BEGIN
    FOR fk IN
        SELECT c.conname, c.conrelid::regclass AS child, c.convalidated, c.condeferrable,
               c.confupdtype, c.confdeltype, c.confmatchtype,
               (SELECT relforcerowsecurity FROM pg_class WHERE oid = c.conrelid) AS child_forced_rls,
               array_agg(child_column.attname::text ORDER BY k.pos) AS child_columns,
               array_agg(parent_column.attname::text ORDER BY k.pos) AS parent_columns,
               string_agg(format('%I', child_column.attname), ', ' ORDER BY k.pos) AS watched_columns
        FROM pg_constraint c
        CROSS JOIN LATERAL unnest(c.conkey, c.confkey) WITH ORDINALITY AS k(child_attnum, parent_attnum, pos)
        JOIN pg_attribute child_column ON child_column.attrelid = c.conrelid AND child_column.attnum = k.child_attnum
        JOIN pg_attribute parent_column ON parent_column.attrelid = c.confrelid AND parent_column.attnum = k.parent_attnum
        WHERE c.contype = 'f' AND c.confrelid = 'warehouse.inventory_lot_record'::regclass
          AND cardinality(c.confkey) > 1
        GROUP BY c.oid
        ORDER BY c.conrelid, c.conname
    LOOP
        IF NOT fk.convalidated OR fk.condeferrable OR fk.confupdtype <> 'a'
           OR fk.confdeltype <> 'a' OR fk.confmatchtype <> 's'
           OR fk.parent_columns NOT IN (
                ARRAY['tenant_id','workspace_id','id'],
                ARRAY['tenant_id','workspace_id','warehouse_id','zone_id','id']
           )
           OR fk.child_columns[1:2] <> ARRAY['tenant_id','workspace_id']
           OR (cardinality(fk.child_columns) = 5 AND fk.child_columns[3:4] <> ARRAY['warehouse_id','zone_id']) THEN
            RAISE EXCEPTION 'V54 found an unsupported inventory lot foreign key: %', fk.conname;
        END IF;

        -- PostgreSQL's initial FK validation queries both tables as the
        -- migration owner. Let it inspect every child row during that
        -- transactional DDL, including rows hidden by forced scope policies.
        IF fk.child_forced_rls THEN
            EXECUTE format('ALTER TABLE %s NO FORCE ROW LEVEL SECURITY', fk.child);
        END IF;
        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I, ADD CONSTRAINT %I FOREIGN KEY (%I) REFERENCES warehouse.inventory_lot_record (id)',
                       fk.child, fk.conname, fk.conname, fk.child_columns[cardinality(fk.child_columns)]);
        EXECUTE format('CREATE TRIGGER %I BEFORE INSERT OR UPDATE OF %s ON %s FOR EACH ROW EXECUTE FUNCTION warehouse.require_inventory_lot_reference_scope(%L, %L, %L)',
                       'scope_' || fk.conname, fk.watched_columns, fk.child,
                       fk.child_columns[cardinality(fk.child_columns)], fk.conname, cardinality(fk.child_columns) = 5);
        IF fk.child_forced_rls THEN
            EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', fk.child);
        END IF;
        converted := converted + 1;
    END LOOP;
    IF converted <> 11 THEN
        RAISE EXCEPTION 'V54 expected 11 scoped lot foreign keys, found %', converted;
    END IF;
END;
$$;

DROP POLICY inventory_lot_tenant_workspace_scope ON warehouse.inventory_lot_record;
ALTER TABLE warehouse.inventory_lot_record
    DROP COLUMN tenant_id,
    DROP COLUMN workspace_id,
    DROP COLUMN warehouse_id,
    DROP COLUMN catalog_item_id,
    DROP COLUMN sku_id,
    DROP COLUMN batch_number,
    ADD FOREIGN KEY (zone_id) REFERENCES warehouse.storage_zone (id),
    ADD FOREIGN KEY (id) REFERENCES warehouse.inventory_lot_batch_key (lot_id) DEFERRABLE INITIALLY DEFERRED;
CREATE INDEX ix_inventory_lot_zone_fefo
    ON warehouse.inventory_lot_record (zone_id, status, expiration_date, received_at, id);
CREATE INDEX ix_inventory_lot_batch_key_lookup ON warehouse.inventory_lot_batch_key (batch_number, lot_id);
CREATE INDEX ix_inventory_lot_batch_key_sku ON warehouse.inventory_lot_batch_key (sku_id, lot_id);

CREATE POLICY inventory_lot_zone_scope ON warehouse.inventory_lot_record USING (
    EXISTS (
        SELECT 1 FROM warehouse.storage_zone z
        WHERE z.id = inventory_lot_record.zone_id
          AND z.tenant_id::text = current_setting('app.current_tenant_id', true)
          AND z.workspace_id::text = current_setting('app.current_workspace_id', true)
    )
);
ALTER TABLE warehouse.inventory_lot_record FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.storage_zone FORCE ROW LEVEL SECURITY;

ALTER TABLE warehouse.inventory_lot_batch_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE warehouse.inventory_lot_batch_key FORCE ROW LEVEL SECURITY;
CREATE POLICY inventory_lot_batch_scope ON warehouse.inventory_lot_batch_key USING (
    EXISTS (SELECT 1 FROM warehouse.inventory_lot_record l WHERE l.id = inventory_lot_batch_key.lot_id)
);
REVOKE ALL ON warehouse.inventory_lot_batch_key FROM PUBLIC, nexa_runtime;
GRANT SELECT, INSERT ON warehouse.inventory_lot_batch_key TO nexa_runtime;
GRANT SELECT ON warehouse.inventory_lot_batch_key TO nexa_business_traceability_worker;
GRANT SELECT ON warehouse.inventory_lot_batch_key TO nexa_warehouse_reservation_expiry_worker;
GRANT SELECT (id, tenant_id, workspace_id, warehouse_id) ON warehouse.storage_zone
    TO nexa_warehouse_reservation_expiry_worker;

-- The view reconstructs scope for existing query and worker contracts. Stock
-- updates, compare-and-set and row locks still target the single stored row.
CREATE VIEW warehouse.inventory_lot WITH (security_invoker = true) AS
SELECT l.id,
       (SELECT z.tenant_id FROM warehouse.storage_zone z WHERE z.id = l.zone_id) AS tenant_id,
       (SELECT z.workspace_id FROM warehouse.storage_zone z WHERE z.id = l.zone_id) AS workspace_id,
       (SELECT z.warehouse_id FROM warehouse.storage_zone z WHERE z.id = l.zone_id) AS warehouse_id,
       l.zone_id,
       (SELECT b.catalog_item_id FROM warehouse.inventory_lot_batch_key b WHERE b.lot_id = l.id) AS catalog_item_id,
       (SELECT b.batch_number FROM warehouse.inventory_lot_batch_key b WHERE b.lot_id = l.id) AS batch_number,
       l.expiration_date, l.received_at, l.stock_quantity, l.reserved_quantity, l.unit, l.status,
       l.temperature_range_snapshot, l.version, l.temperature_value,
       (SELECT b.sku_id FROM warehouse.inventory_lot_batch_key b WHERE b.lot_id = l.id) AS sku_id,
       l.temperature_evidence_object_id, l.temperature_recorded_by_membership_id, l.temperature_recorded_at,
       l.production_date
FROM warehouse.inventory_lot_record l;

ALTER VIEW warehouse.inventory_lot ALTER COLUMN reserved_quantity SET DEFAULT 0;
ALTER VIEW warehouse.inventory_lot ALTER COLUMN version SET DEFAULT 0;
ALTER VIEW warehouse.inventory_lot ALTER COLUMN status SET DEFAULT 'AVAILABLE';

CREATE FUNCTION warehouse.validate_inventory_lot_batch_key()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM warehouse.inventory_lot_record l
        JOIN warehouse.storage_zone z ON z.id = l.zone_id
        JOIN catalog_management.sellable_sku sku ON sku.id = NEW.sku_id
             AND (sku.tenant_id, sku.workspace_id) = (z.tenant_id, z.workspace_id)
        WHERE l.id = NEW.lot_id AND z.warehouse_id = NEW.warehouse_id
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Lot batch key does not match its warehouse and SKU scope';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION warehouse.validate_inventory_lot_batch_key() FROM PUBLIC;
CREATE TRIGGER validate_inventory_lot_batch_key
    BEFORE INSERT OR UPDATE ON warehouse.inventory_lot_batch_key
    FOR EACH ROW EXECUTE FUNCTION warehouse.validate_inventory_lot_batch_key();

CREATE FUNCTION warehouse.insert_scoped_inventory_lot()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM warehouse.storage_zone z
        WHERE (z.id, z.tenant_id, z.workspace_id, z.warehouse_id)
            = (NEW.zone_id, NEW.tenant_id, NEW.workspace_id, NEW.warehouse_id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Inventory lot does not match the supplied zone scope';
    END IF;
    INSERT INTO warehouse.inventory_lot_record
        (id, zone_id, expiration_date, received_at, stock_quantity, reserved_quantity, unit, status,
         temperature_range_snapshot, version, temperature_value, temperature_evidence_object_id,
         temperature_recorded_by_membership_id, temperature_recorded_at, production_date)
    VALUES (NEW.id, NEW.zone_id, NEW.expiration_date, NEW.received_at, NEW.stock_quantity, NEW.reserved_quantity,
         NEW.unit, NEW.status, NEW.temperature_range_snapshot, NEW.version, NEW.temperature_value,
         NEW.temperature_evidence_object_id, NEW.temperature_recorded_by_membership_id,
         NEW.temperature_recorded_at, NEW.production_date);
    INSERT INTO warehouse.inventory_lot_batch_key (lot_id, warehouse_id, catalog_item_id, sku_id, batch_number)
    VALUES (NEW.id, NEW.warehouse_id, NEW.catalog_item_id, NEW.sku_id, NEW.batch_number);
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION warehouse.insert_scoped_inventory_lot() FROM PUBLIC;
CREATE TRIGGER insert_scoped_inventory_lot INSTEAD OF INSERT ON warehouse.inventory_lot
    FOR EACH ROW EXECUTE FUNCTION warehouse.insert_scoped_inventory_lot();

-- A transfer creates or updates a destination lot. It does not move the
-- identity or location of a lot that historical facts already reference.
CREATE FUNCTION warehouse.reject_inventory_lot_scope_change()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Inventory lot scope and location are immutable';
END;
$$;
REVOKE ALL ON FUNCTION warehouse.reject_inventory_lot_scope_change() FROM PUBLIC;
CREATE TRIGGER keep_inventory_lot_location BEFORE UPDATE OF id, zone_id ON warehouse.inventory_lot_record
    FOR EACH ROW WHEN ((OLD.id, OLD.zone_id) IS DISTINCT FROM (NEW.id, NEW.zone_id))
    EXECUTE FUNCTION warehouse.reject_inventory_lot_scope_change();
CREATE TRIGGER keep_storage_zone_scope BEFORE UPDATE OF id, tenant_id, workspace_id, warehouse_id ON warehouse.storage_zone
    FOR EACH ROW WHEN ((OLD.id, OLD.tenant_id, OLD.workspace_id, OLD.warehouse_id)
                      IS DISTINCT FROM (NEW.id, NEW.tenant_id, NEW.workspace_id, NEW.warehouse_id))
    EXECUTE FUNCTION warehouse.reject_inventory_lot_scope_change();
CREATE TRIGGER keep_inventory_sku_scope BEFORE UPDATE OF tenant_id, workspace_id ON catalog_management.sellable_sku
    FOR EACH ROW WHEN ((OLD.tenant_id, OLD.workspace_id) IS DISTINCT FROM (NEW.tenant_id, NEW.workspace_id))
    EXECUTE FUNCTION warehouse.reject_inventory_lot_scope_change();

REVOKE ALL ON warehouse.inventory_lot FROM PUBLIC, nexa_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON warehouse.inventory_lot TO nexa_runtime;
GRANT SELECT, UPDATE ON warehouse.inventory_lot TO nexa_business_traceability_worker;

-- An invoker view checks the columns in its definition. Keep the dedicated
-- worker's projection limited to the columns already granted in V27.
CREATE VIEW warehouse.inventory_lot_for_expiry WITH (security_invoker = true) AS
SELECT l.id,
       (SELECT z.tenant_id FROM warehouse.storage_zone z WHERE z.id = l.zone_id) AS tenant_id,
       (SELECT z.workspace_id FROM warehouse.storage_zone z WHERE z.id = l.zone_id) AS workspace_id,
       (SELECT z.warehouse_id FROM warehouse.storage_zone z WHERE z.id = l.zone_id) AS warehouse_id,
       l.zone_id,
       (SELECT b.catalog_item_id FROM warehouse.inventory_lot_batch_key b WHERE b.lot_id = l.id) AS catalog_item_id,
       (SELECT b.sku_id FROM warehouse.inventory_lot_batch_key b WHERE b.lot_id = l.id) AS sku_id,
       (SELECT b.batch_number FROM warehouse.inventory_lot_batch_key b WHERE b.lot_id = l.id) AS batch_number,
       l.expiration_date, l.received_at, l.production_date, l.stock_quantity, l.reserved_quantity,
       l.unit, l.status, l.version
FROM warehouse.inventory_lot_record l;
REVOKE ALL ON warehouse.inventory_lot_for_expiry FROM PUBLIC;
GRANT SELECT, UPDATE (reserved_quantity, version) ON warehouse.inventory_lot_for_expiry
    TO nexa_warehouse_reservation_expiry_worker;
