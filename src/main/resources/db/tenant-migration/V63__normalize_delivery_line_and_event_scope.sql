-- Preserve delivered quantities, continuation snapshots and arrival evidence.
-- Derive the scope of each append-only fact from its owning aggregate.
ALTER TABLE logistics.delivery_attempt_line NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery_attempt NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.continuation_delivery_line NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.continuation_delivery NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery_event NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.fulfillment_line NO FORCE ROW LEVEL SECURITY;

ALTER TABLE logistics.delivery_attempt_line RENAME TO delivery_attempt_line_record;
DROP POLICY logistics_tenant_workspace_scope ON logistics.delivery_attempt_line_record;
ALTER TABLE logistics.delivery_attempt_line_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (delivery_attempt_id) REFERENCES logistics.delivery_attempt(id),
    ADD FOREIGN KEY (fulfillment_line_id) REFERENCES logistics.fulfillment_line(id),
    ADD CONSTRAINT uq_delivery_attempt_line_item UNIQUE (delivery_attempt_id,catalog_item_id);
CREATE POLICY delivery_attempt_line_parent_scope ON logistics.delivery_attempt_line_record USING (
    EXISTS (SELECT 1 FROM logistics.delivery_attempt p WHERE p.id=delivery_attempt_line_record.delivery_attempt_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE FUNCTION logistics.validate_delivery_attempt_line_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NEW.fulfillment_line_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM logistics.delivery_attempt p JOIN logistics.fulfillment_line f
          ON (f.tenant_id,f.workspace_id)=(p.tenant_id,p.workspace_id)
        WHERE p.id=NEW.delivery_attempt_id AND f.id=NEW.fulfillment_line_id
    ) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Fulfillment line must belong to the owning workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_delivery_attempt_line_scope BEFORE INSERT ON logistics.delivery_attempt_line_record
    FOR EACH ROW EXECUTE FUNCTION logistics.validate_delivery_attempt_line_scope();
REVOKE ALL ON FUNCTION logistics.validate_delivery_attempt_line_scope() FROM PUBLIC;
CREATE VIEW logistics.delivery_attempt_line WITH (security_invoker=true) AS
SELECT r.id, (SELECT p.tenant_id FROM logistics.delivery_attempt p WHERE p.id=r.delivery_attempt_id) AS tenant_id, (SELECT p.workspace_id FROM logistics.delivery_attempt p WHERE p.id=r.delivery_attempt_id) AS workspace_id, r.delivery_attempt_id, r.catalog_item_id, r.quantity, r.unit, r.created_at, r.fulfillment_line_id, r.sku_id, r.attempted_quantity, r.received_quantity
FROM logistics.delivery_attempt_line_record r;
CREATE FUNCTION logistics.insert_scoped_delivery_attempt_line()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM logistics.delivery_attempt p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.delivery_attempt_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Delivery line does not match the owning aggregate scope';
    END IF;
    INSERT INTO logistics.delivery_attempt_line_record
        (id,delivery_attempt_id,catalog_item_id,quantity,unit,created_at,fulfillment_line_id,sku_id,attempted_quantity,received_quantity)
    VALUES (NEW.id,NEW.delivery_attempt_id,NEW.catalog_item_id,NEW.quantity,NEW.unit,NEW.created_at,NEW.fulfillment_line_id,NEW.sku_id,NEW.attempted_quantity,NEW.received_quantity);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_delivery_attempt_line INSTEAD OF INSERT ON logistics.delivery_attempt_line
    FOR EACH ROW EXECUTE FUNCTION logistics.insert_scoped_delivery_attempt_line();
REVOKE ALL ON FUNCTION logistics.insert_scoped_delivery_attempt_line() FROM PUBLIC;
REVOKE ALL ON logistics.delivery_attempt_line FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON logistics.delivery_attempt_line TO nexa_runtime;
GRANT SELECT ON logistics.delivery_attempt_line TO nexa_business_traceability_worker;
ALTER TABLE logistics.delivery_attempt_line_record FORCE ROW LEVEL SECURITY;

ALTER TABLE logistics.continuation_delivery_line RENAME TO continuation_delivery_line_record;
DROP POLICY logistics_tenant_workspace_scope ON logistics.continuation_delivery_line_record;
ALTER TABLE logistics.continuation_delivery_line_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (continuation_delivery_id) REFERENCES logistics.continuation_delivery(id),
    ADD FOREIGN KEY (fulfillment_line_id) REFERENCES logistics.fulfillment_line(id),
    ADD CONSTRAINT uq_continuation_delivery_line_item UNIQUE (continuation_delivery_id,catalog_item_id);
CREATE POLICY continuation_delivery_line_parent_scope ON logistics.continuation_delivery_line_record USING (
    EXISTS (SELECT 1 FROM logistics.continuation_delivery p WHERE p.id=continuation_delivery_line_record.continuation_delivery_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE FUNCTION logistics.validate_continuation_delivery_line_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NEW.fulfillment_line_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM logistics.continuation_delivery p JOIN logistics.fulfillment_line f
          ON (f.tenant_id,f.workspace_id)=(p.tenant_id,p.workspace_id)
        WHERE p.id=NEW.continuation_delivery_id AND f.id=NEW.fulfillment_line_id
    ) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Fulfillment line must belong to the owning workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_continuation_delivery_line_scope BEFORE INSERT ON logistics.continuation_delivery_line_record
    FOR EACH ROW EXECUTE FUNCTION logistics.validate_continuation_delivery_line_scope();
REVOKE ALL ON FUNCTION logistics.validate_continuation_delivery_line_scope() FROM PUBLIC;
CREATE VIEW logistics.continuation_delivery_line WITH (security_invoker=true) AS
SELECT r.id, (SELECT p.tenant_id FROM logistics.continuation_delivery p WHERE p.id=r.continuation_delivery_id) AS tenant_id, (SELECT p.workspace_id FROM logistics.continuation_delivery p WHERE p.id=r.continuation_delivery_id) AS workspace_id, r.continuation_delivery_id, r.catalog_item_id, r.quantity, r.unit, r.created_at, r.fulfillment_line_id, r.sku_id
FROM logistics.continuation_delivery_line_record r;
CREATE FUNCTION logistics.insert_scoped_continuation_delivery_line()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM logistics.continuation_delivery p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.continuation_delivery_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Delivery line does not match the owning aggregate scope';
    END IF;
    INSERT INTO logistics.continuation_delivery_line_record
        (id,continuation_delivery_id,catalog_item_id,quantity,unit,created_at,fulfillment_line_id,sku_id)
    VALUES (NEW.id,NEW.continuation_delivery_id,NEW.catalog_item_id,NEW.quantity,NEW.unit,NEW.created_at,NEW.fulfillment_line_id,NEW.sku_id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_continuation_delivery_line INSTEAD OF INSERT ON logistics.continuation_delivery_line
    FOR EACH ROW EXECUTE FUNCTION logistics.insert_scoped_continuation_delivery_line();
REVOKE ALL ON FUNCTION logistics.insert_scoped_continuation_delivery_line() FROM PUBLIC;
REVOKE ALL ON logistics.continuation_delivery_line FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON logistics.continuation_delivery_line TO nexa_runtime;
GRANT SELECT ON logistics.continuation_delivery_line TO nexa_business_traceability_worker;
ALTER TABLE logistics.continuation_delivery_line_record FORCE ROW LEVEL SECURITY;

ALTER TABLE logistics.delivery_event RENAME TO delivery_event_record;
DROP POLICY v15_tws_logistics_delivery_event_0b27366a9be0 ON logistics.delivery_event_record;
ALTER TABLE logistics.delivery_event_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (delivery_id) REFERENCES logistics.delivery(id);
CREATE INDEX ix_delivery_event_time ON logistics.delivery_event_record (delivery_id,occurred_at,id);
CREATE UNIQUE INDEX uq_delivery_event_driver_arrival_attempt ON logistics.delivery_event_record (delivery_id,attempt_id)
    WHERE event_type='DRIVER_ARRIVED';
CREATE POLICY delivery_event_parent_scope ON logistics.delivery_event_record USING (
    EXISTS (SELECT 1 FROM logistics.delivery p WHERE p.id=delivery_event_record.delivery_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);
-- The existing physical trigger still runs for every insert, including direct
-- writes to the normalized record. Active attempt and assignment must agree.
CREATE OR REPLACE FUNCTION logistics.require_current_driver_arrival_attempt()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NEW.event_type = 'DRIVER_ARRIVED' AND NOT EXISTS (
        SELECT 1 FROM logistics.delivery p
        JOIN logistics.delivery_active_attempt a
          ON (a.delivery_id,a.tenant_id,a.workspace_id)=(p.id,p.tenant_id,p.workspace_id)
        JOIN logistics.delivery_assignment d
          ON (d.delivery_id,d.tenant_id,d.workspace_id)=(p.id,p.tenant_id,p.workspace_id)
          AND d.responsible_membership_id=a.started_by_membership_id
        WHERE p.id=NEW.delivery_id AND a.id=NEW.attempt_id
          AND a.started_by_membership_id=NEW.actor_membership_id
    ) THEN
        RAISE EXCEPTION 'Driver arrival requires the current assigned attempt';
    END IF;
    RETURN NEW;
END;
$$;
CREATE VIEW logistics.delivery_event WITH (security_invoker=true) AS
SELECT r.id,
    (SELECT p.tenant_id FROM logistics.delivery p WHERE p.id=r.delivery_id) AS tenant_id,
    (SELECT p.workspace_id FROM logistics.delivery p WHERE p.id=r.delivery_id) AS workspace_id,
    r.delivery_id,r.event_type,r.actor_membership_id,r.reason,r.occurred_at,r.attempt_id
FROM logistics.delivery_event_record r;
CREATE FUNCTION logistics.insert_scoped_delivery_event()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM logistics.delivery p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.delivery_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Delivery event does not match the owning aggregate scope';
    END IF;
    INSERT INTO logistics.delivery_event_record
        (id,delivery_id,event_type,actor_membership_id,reason,occurred_at,attempt_id)
    VALUES (NEW.id,NEW.delivery_id,NEW.event_type,NEW.actor_membership_id,NEW.reason,NEW.occurred_at,NEW.attempt_id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_delivery_event INSTEAD OF INSERT ON logistics.delivery_event
    FOR EACH ROW EXECUTE FUNCTION logistics.insert_scoped_delivery_event();
REVOKE ALL ON FUNCTION logistics.insert_scoped_delivery_event() FROM PUBLIC;
REVOKE ALL ON logistics.delivery_event FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON logistics.delivery_event TO nexa_runtime;
ALTER TABLE logistics.delivery_event_record FORCE ROW LEVEL SECURITY;

-- The parent identity and scope must stay fixed. Delivery attempts already
-- reject all UPDATE and DELETE operations through their append-only trigger.
CREATE TRIGGER keep_continuation_line_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON logistics.continuation_delivery
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION logistics.reject_event_parent_scope_move();
CREATE TRIGGER keep_delivery_event_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON logistics.delivery
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION logistics.reject_event_parent_scope_move();
CREATE TRIGGER keep_delivery_fulfillment_line_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON logistics.fulfillment_line
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION logistics.reject_event_parent_scope_move();
ALTER TABLE logistics.delivery_attempt FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.continuation_delivery FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.fulfillment_line FORCE ROW LEVEL SECURITY;
