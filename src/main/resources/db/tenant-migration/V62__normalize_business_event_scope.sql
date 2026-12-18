-- Preserve business event identities, timestamps, actor and transition facts.
-- Where the event has a single owning aggregate, derive its scope from that aggregate.
ALTER TABLE sales.purchase_request_event NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.purchase_request NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.sales_order_event NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.sales_order NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.dispatch_event NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.dispatch_order NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.fulfillment_event NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.fulfillment NO FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.physical_allocation_event NO FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.physical_allocation NO FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.inventory_transfer_history NO FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.inventory_transfer NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery_load_event NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery_load NO FORCE ROW LEVEL SECURITY;

ALTER TABLE sales.purchase_request_event RENAME TO purchase_request_event_record;
DROP POLICY sales_purchase_request_event_tenant_workspace_scope ON sales.purchase_request_event_record;
ALTER TABLE sales.purchase_request_event_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (purchase_request_id) REFERENCES sales.purchase_request (id);
CREATE INDEX ix_purchase_request_event_parent_v62 ON sales.purchase_request_event_record (purchase_request_id, occurred_at, id);
CREATE POLICY purchase_request_event_parent_scope ON sales.purchase_request_event_record USING (
    EXISTS (SELECT 1 FROM sales.purchase_request b WHERE b.id=purchase_request_event_record.purchase_request_id
        AND b.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND b.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW sales.purchase_request_event WITH (security_invoker=true) AS
SELECT
    e.id,
    e.purchase_request_id,
    (SELECT b.tenant_id FROM sales.purchase_request b WHERE b.id=e.purchase_request_id) AS tenant_id,
    (SELECT b.workspace_id FROM sales.purchase_request b WHERE b.id=e.purchase_request_id) AS workspace_id,
    e.actor_membership_id,
    e.event_type,
    e.from_status,
    e.to_status,
    e.occurred_at
FROM sales.purchase_request_event_record e;
CREATE FUNCTION sales.insert_scoped_purchase_request_event()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM sales.purchase_request b
        WHERE (b.id,b.tenant_id,b.workspace_id)=(NEW.purchase_request_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Event does not match the owning aggregate scope';
    END IF;
    INSERT INTO sales.purchase_request_event_record
        (id,purchase_request_id,actor_membership_id,event_type,from_status,to_status,occurred_at)
    VALUES (NEW.id,NEW.purchase_request_id,NEW.actor_membership_id,NEW.event_type,NEW.from_status,NEW.to_status,NEW.occurred_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_purchase_request_event INSTEAD OF INSERT ON sales.purchase_request_event
    FOR EACH ROW EXECUTE FUNCTION sales.insert_scoped_purchase_request_event();
REVOKE ALL ON FUNCTION sales.insert_scoped_purchase_request_event() FROM PUBLIC;
REVOKE ALL ON sales.purchase_request_event FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON sales.purchase_request_event TO nexa_runtime;
GRANT INSERT ON sales.purchase_request_event TO nexa_business_traceability_worker;
ALTER TABLE sales.purchase_request_event_record FORCE ROW LEVEL SECURITY;

ALTER TABLE sales.sales_order_event RENAME TO sales_order_event_record;
DROP POLICY sales_sales_order_event_tenant_workspace_scope ON sales.sales_order_event_record;
ALTER TABLE sales.sales_order_event_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (sales_order_id) REFERENCES sales.sales_order (id);
CREATE INDEX ix_sales_order_event_parent_v62 ON sales.sales_order_event_record (sales_order_id, occurred_at, id);
CREATE POLICY sales_order_event_parent_scope ON sales.sales_order_event_record USING (
    EXISTS (SELECT 1 FROM sales.sales_order b WHERE b.id=sales_order_event_record.sales_order_id
        AND b.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND b.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW sales.sales_order_event WITH (security_invoker=true) AS
SELECT
    e.id,
    e.sales_order_id,
    (SELECT b.tenant_id FROM sales.sales_order b WHERE b.id=e.sales_order_id) AS tenant_id,
    (SELECT b.workspace_id FROM sales.sales_order b WHERE b.id=e.sales_order_id) AS workspace_id,
    e.actor_membership_id,
    e.event_type,
    e.from_status,
    e.to_status,
    e.reason,
    e.occurred_at
FROM sales.sales_order_event_record e;
CREATE FUNCTION sales.insert_scoped_sales_order_event()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM sales.sales_order b
        WHERE (b.id,b.tenant_id,b.workspace_id)=(NEW.sales_order_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Event does not match the owning aggregate scope';
    END IF;
    INSERT INTO sales.sales_order_event_record
        (id,sales_order_id,actor_membership_id,event_type,from_status,to_status,reason,occurred_at)
    VALUES (NEW.id,NEW.sales_order_id,NEW.actor_membership_id,NEW.event_type,NEW.from_status,NEW.to_status,NEW.reason,NEW.occurred_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_sales_order_event INSTEAD OF INSERT ON sales.sales_order_event
    FOR EACH ROW EXECUTE FUNCTION sales.insert_scoped_sales_order_event();
REVOKE ALL ON FUNCTION sales.insert_scoped_sales_order_event() FROM PUBLIC;
REVOKE ALL ON sales.sales_order_event FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON sales.sales_order_event TO nexa_runtime;
GRANT INSERT ON sales.sales_order_event TO nexa_business_traceability_worker;
ALTER TABLE sales.sales_order_event_record FORCE ROW LEVEL SECURITY;

ALTER TABLE logistics.dispatch_event RENAME TO dispatch_event_record;
DROP POLICY dispatch_event_tenant_workspace_scope ON logistics.dispatch_event_record;
ALTER TABLE logistics.dispatch_event_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (dispatch_order_id) REFERENCES logistics.dispatch_order (id);
CREATE INDEX ix_dispatch_event_parent_v62 ON logistics.dispatch_event_record (dispatch_order_id, occurred_at, id);
CREATE POLICY dispatch_event_parent_scope ON logistics.dispatch_event_record USING (
    EXISTS (SELECT 1 FROM logistics.dispatch_order b WHERE b.id=dispatch_event_record.dispatch_order_id
        AND b.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND b.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW logistics.dispatch_event WITH (security_invoker=true) AS
SELECT
    e.id,
    (SELECT b.tenant_id FROM logistics.dispatch_order b WHERE b.id=e.dispatch_order_id) AS tenant_id,
    (SELECT b.workspace_id FROM logistics.dispatch_order b WHERE b.id=e.dispatch_order_id) AS workspace_id,
    e.dispatch_order_id,
    e.event_type,
    e.from_status,
    e.to_status,
    e.actor_membership_id,
    e.buyer_visible,
    e.reason,
    e.occurred_at
FROM logistics.dispatch_event_record e;
ALTER VIEW logistics.dispatch_event ALTER COLUMN buyer_visible SET DEFAULT false;
CREATE FUNCTION logistics.insert_scoped_dispatch_event()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM logistics.dispatch_order b
        WHERE (b.id,b.tenant_id,b.workspace_id)=(NEW.dispatch_order_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Event does not match the owning aggregate scope';
    END IF;
    INSERT INTO logistics.dispatch_event_record
        (id,dispatch_order_id,event_type,from_status,to_status,actor_membership_id,buyer_visible,reason,occurred_at)
    VALUES (NEW.id,NEW.dispatch_order_id,NEW.event_type,NEW.from_status,NEW.to_status,NEW.actor_membership_id,NEW.buyer_visible,NEW.reason,NEW.occurred_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_dispatch_event INSTEAD OF INSERT ON logistics.dispatch_event
    FOR EACH ROW EXECUTE FUNCTION logistics.insert_scoped_dispatch_event();
REVOKE ALL ON FUNCTION logistics.insert_scoped_dispatch_event() FROM PUBLIC;
REVOKE ALL ON logistics.dispatch_event FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON logistics.dispatch_event TO nexa_runtime;
GRANT INSERT ON logistics.dispatch_event TO nexa_business_traceability_worker;
ALTER TABLE logistics.dispatch_event_record FORCE ROW LEVEL SECURITY;

ALTER TABLE logistics.fulfillment_event RENAME TO fulfillment_event_record;
DROP POLICY v15_tws_logistics_fulfillment_ev_105aa93511a3 ON logistics.fulfillment_event_record;
ALTER TABLE logistics.fulfillment_event_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (fulfillment_id) REFERENCES logistics.fulfillment (id);
CREATE INDEX ix_fulfillment_event_parent_v62 ON logistics.fulfillment_event_record (fulfillment_id, occurred_at, id);
CREATE POLICY fulfillment_event_parent_scope ON logistics.fulfillment_event_record USING (
    EXISTS (SELECT 1 FROM logistics.fulfillment b WHERE b.id=fulfillment_event_record.fulfillment_id
        AND b.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND b.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW logistics.fulfillment_event WITH (security_invoker=true) AS
SELECT
    e.id,
    (SELECT b.tenant_id FROM logistics.fulfillment b WHERE b.id=e.fulfillment_id) AS tenant_id,
    (SELECT b.workspace_id FROM logistics.fulfillment b WHERE b.id=e.fulfillment_id) AS workspace_id,
    e.fulfillment_id,
    e.event_type,
    e.from_status,
    e.to_status,
    e.actor_membership_id,
    e.reason,
    e.occurred_at
FROM logistics.fulfillment_event_record e;
CREATE FUNCTION logistics.insert_scoped_fulfillment_event()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM logistics.fulfillment b
        WHERE (b.id,b.tenant_id,b.workspace_id)=(NEW.fulfillment_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Event does not match the owning aggregate scope';
    END IF;
    INSERT INTO logistics.fulfillment_event_record
        (id,fulfillment_id,event_type,from_status,to_status,actor_membership_id,reason,occurred_at)
    VALUES (NEW.id,NEW.fulfillment_id,NEW.event_type,NEW.from_status,NEW.to_status,NEW.actor_membership_id,NEW.reason,NEW.occurred_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_fulfillment_event INSTEAD OF INSERT ON logistics.fulfillment_event
    FOR EACH ROW EXECUTE FUNCTION logistics.insert_scoped_fulfillment_event();
REVOKE ALL ON FUNCTION logistics.insert_scoped_fulfillment_event() FROM PUBLIC;
REVOKE ALL ON logistics.fulfillment_event FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON logistics.fulfillment_event TO nexa_runtime;
ALTER TABLE logistics.fulfillment_event_record FORCE ROW LEVEL SECURITY;

ALTER TABLE warehouse.physical_allocation_event RENAME TO physical_allocation_event_record;
DROP POLICY v15_tws_warehouse_physical_alloc_6cc1ba1f579b ON warehouse.physical_allocation_event_record;
ALTER TABLE warehouse.physical_allocation_event_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (physical_allocation_id) REFERENCES warehouse.physical_allocation (id);
CREATE INDEX ix_physical_allocation_event_parent_v62 ON warehouse.physical_allocation_event_record (physical_allocation_id, occurred_at, id);
CREATE POLICY physical_allocation_event_parent_scope ON warehouse.physical_allocation_event_record USING (
    EXISTS (SELECT 1 FROM warehouse.physical_allocation b WHERE b.id=physical_allocation_event_record.physical_allocation_id
        AND b.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND b.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW warehouse.physical_allocation_event WITH (security_invoker=true) AS
SELECT
    e.id,
    (SELECT b.tenant_id FROM warehouse.physical_allocation b WHERE b.id=e.physical_allocation_id) AS tenant_id,
    (SELECT b.workspace_id FROM warehouse.physical_allocation b WHERE b.id=e.physical_allocation_id) AS workspace_id,
    e.physical_allocation_id,
    e.event_type,
    e.actor_membership_id,
    e.reason,
    e.occurred_at
FROM warehouse.physical_allocation_event_record e;
CREATE FUNCTION warehouse.insert_scoped_physical_allocation_event()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM warehouse.physical_allocation b
        WHERE (b.id,b.tenant_id,b.workspace_id)=(NEW.physical_allocation_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Event does not match the owning aggregate scope';
    END IF;
    INSERT INTO warehouse.physical_allocation_event_record
        (id,physical_allocation_id,event_type,actor_membership_id,reason,occurred_at)
    VALUES (NEW.id,NEW.physical_allocation_id,NEW.event_type,NEW.actor_membership_id,NEW.reason,NEW.occurred_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_physical_allocation_event INSTEAD OF INSERT ON warehouse.physical_allocation_event
    FOR EACH ROW EXECUTE FUNCTION warehouse.insert_scoped_physical_allocation_event();
REVOKE ALL ON FUNCTION warehouse.insert_scoped_physical_allocation_event() FROM PUBLIC;
REVOKE ALL ON warehouse.physical_allocation_event FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON warehouse.physical_allocation_event TO nexa_runtime;
ALTER TABLE warehouse.physical_allocation_event_record FORCE ROW LEVEL SECURITY;

ALTER TABLE warehouse.inventory_transfer_history RENAME TO inventory_transfer_history_record;
DROP POLICY inventory_transfer_history_tenant_workspace_scope ON warehouse.inventory_transfer_history_record;
ALTER TABLE warehouse.inventory_transfer_history_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (transfer_id) REFERENCES warehouse.inventory_transfer (id),
    ADD CONSTRAINT uq_inventory_transfer_history_version UNIQUE (transfer_id,transfer_version);
CREATE INDEX ix_inventory_transfer_history_parent_v62 ON warehouse.inventory_transfer_history_record (transfer_id, occurred_at, id);
CREATE POLICY inventory_transfer_history_parent_scope ON warehouse.inventory_transfer_history_record USING (
    EXISTS (SELECT 1 FROM warehouse.inventory_transfer b WHERE b.id=inventory_transfer_history_record.transfer_id
        AND b.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND b.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW warehouse.inventory_transfer_history WITH (security_invoker=true) AS
SELECT
    e.id,
    (SELECT b.tenant_id FROM warehouse.inventory_transfer b WHERE b.id=e.transfer_id) AS tenant_id,
    (SELECT b.workspace_id FROM warehouse.inventory_transfer b WHERE b.id=e.transfer_id) AS workspace_id,
    e.transfer_id,
    e.from_status,
    e.to_status,
    e.transfer_version,
    e.actor_membership_id,
    e.correlation_id,
    e.occurred_at
FROM warehouse.inventory_transfer_history_record e;
CREATE FUNCTION warehouse.insert_scoped_inventory_transfer_history()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM warehouse.inventory_transfer b
        WHERE (b.id,b.tenant_id,b.workspace_id)=(NEW.transfer_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Event does not match the owning aggregate scope';
    END IF;
    INSERT INTO warehouse.inventory_transfer_history_record
        (id,transfer_id,from_status,to_status,transfer_version,actor_membership_id,correlation_id,occurred_at)
    VALUES (NEW.id,NEW.transfer_id,NEW.from_status,NEW.to_status,NEW.transfer_version,NEW.actor_membership_id,NEW.correlation_id,NEW.occurred_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_inventory_transfer_history INSTEAD OF INSERT ON warehouse.inventory_transfer_history
    FOR EACH ROW EXECUTE FUNCTION warehouse.insert_scoped_inventory_transfer_history();
REVOKE ALL ON FUNCTION warehouse.insert_scoped_inventory_transfer_history() FROM PUBLIC;
REVOKE ALL ON warehouse.inventory_transfer_history FROM PUBLIC;
GRANT SELECT,INSERT ON warehouse.inventory_transfer_history TO nexa_runtime;
ALTER TABLE warehouse.inventory_transfer_history_record FORCE ROW LEVEL SECURITY;

ALTER TABLE logistics.delivery_load_event RENAME TO delivery_load_event_record;
DROP POLICY v132_delivery_load_event_scope ON logistics.delivery_load_event_record;
ALTER TABLE logistics.delivery_load_event_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (load_id) REFERENCES logistics.delivery_load (id),
    ADD CONSTRAINT uq_delivery_load_event_sequence UNIQUE (load_id,event_number);
CREATE INDEX ix_delivery_load_event_parent_v62 ON logistics.delivery_load_event_record (load_id, occurred_at, id);
CREATE POLICY delivery_load_event_parent_scope ON logistics.delivery_load_event_record USING (
    EXISTS (SELECT 1 FROM logistics.delivery_load b WHERE b.id=delivery_load_event_record.load_id
        AND b.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND b.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW logistics.delivery_load_event WITH (security_invoker=true) AS
SELECT
    e.id,
    (SELECT b.tenant_id FROM logistics.delivery_load b WHERE b.id=e.load_id) AS tenant_id,
    (SELECT b.workspace_id FROM logistics.delivery_load b WHERE b.id=e.load_id) AS workspace_id,
    e.load_id,
    e.event_number,
    e.event_type,
    e.previous_status,
    e.new_status,
    e.actor_membership_id,
    e.affected_driver_membership_id,
    e.vehicle_reference,
    e.reason,
    e.previous_stop_order,
    e.new_stop_order,
    e.capacity_sufficient,
    e.handling_compatible,
    e.zone_reasonable,
    e.no_exclusive_transport_restriction,
    e.attested_by_membership_id,
    e.attested_at,
    e.attestation_observation,
    e.occurred_at
FROM logistics.delivery_load_event_record e;
ALTER VIEW logistics.delivery_load_event ALTER COLUMN previous_stop_order SET DEFAULT '[]'::jsonb;
ALTER VIEW logistics.delivery_load_event ALTER COLUMN new_stop_order SET DEFAULT '[]'::jsonb;
CREATE FUNCTION logistics.insert_scoped_delivery_load_event()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM logistics.delivery_load b
        WHERE (b.id,b.tenant_id,b.workspace_id)=(NEW.load_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Event does not match the owning aggregate scope';
    END IF;
    INSERT INTO logistics.delivery_load_event_record
        (id,load_id,event_number,event_type,previous_status,new_status,actor_membership_id,affected_driver_membership_id,vehicle_reference,reason,previous_stop_order,new_stop_order,capacity_sufficient,handling_compatible,zone_reasonable,no_exclusive_transport_restriction,attested_by_membership_id,attested_at,attestation_observation,occurred_at)
    VALUES (NEW.id,NEW.load_id,NEW.event_number,NEW.event_type,NEW.previous_status,NEW.new_status,NEW.actor_membership_id,NEW.affected_driver_membership_id,NEW.vehicle_reference,NEW.reason,NEW.previous_stop_order,NEW.new_stop_order,NEW.capacity_sufficient,NEW.handling_compatible,NEW.zone_reasonable,NEW.no_exclusive_transport_restriction,NEW.attested_by_membership_id,NEW.attested_at,NEW.attestation_observation,NEW.occurred_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_delivery_load_event INSTEAD OF INSERT ON logistics.delivery_load_event
    FOR EACH ROW EXECUTE FUNCTION logistics.insert_scoped_delivery_load_event();
REVOKE ALL ON FUNCTION logistics.insert_scoped_delivery_load_event() FROM PUBLIC;
REVOKE ALL ON logistics.delivery_load_event FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON logistics.delivery_load_event TO nexa_runtime;
ALTER TABLE logistics.delivery_load_event_record FORCE ROW LEVEL SECURITY;

-- An event-derived scope cannot change when the owning aggregate is updated.
CREATE FUNCTION sales.reject_event_parent_scope_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Event aggregate scope is immutable';
END;
$$;
REVOKE ALL ON FUNCTION sales.reject_event_parent_scope_move() FROM PUBLIC;
CREATE FUNCTION logistics.reject_event_parent_scope_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Event aggregate scope is immutable';
END;
$$;
REVOKE ALL ON FUNCTION logistics.reject_event_parent_scope_move() FROM PUBLIC;
CREATE FUNCTION warehouse.reject_event_parent_scope_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Event aggregate scope is immutable';
END;
$$;
REVOKE ALL ON FUNCTION warehouse.reject_event_parent_scope_move() FROM PUBLIC;
CREATE TRIGGER keep_purchase_request_event_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON sales.purchase_request
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION sales.reject_event_parent_scope_move();
ALTER TABLE sales.purchase_request FORCE ROW LEVEL SECURITY;
CREATE TRIGGER keep_sales_order_event_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON sales.sales_order
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION sales.reject_event_parent_scope_move();
ALTER TABLE sales.sales_order FORCE ROW LEVEL SECURITY;
CREATE TRIGGER keep_dispatch_order_event_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON logistics.dispatch_order
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION logistics.reject_event_parent_scope_move();
ALTER TABLE logistics.dispatch_order FORCE ROW LEVEL SECURITY;
CREATE TRIGGER keep_fulfillment_event_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON logistics.fulfillment
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION logistics.reject_event_parent_scope_move();
ALTER TABLE logistics.fulfillment FORCE ROW LEVEL SECURITY;
CREATE TRIGGER keep_physical_allocation_event_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON warehouse.physical_allocation
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION warehouse.reject_event_parent_scope_move();
ALTER TABLE warehouse.physical_allocation FORCE ROW LEVEL SECURITY;
CREATE TRIGGER keep_inventory_transfer_event_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON warehouse.inventory_transfer
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION warehouse.reject_event_parent_scope_move();
ALTER TABLE warehouse.inventory_transfer FORCE ROW LEVEL SECURITY;
CREATE TRIGGER keep_delivery_load_event_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON logistics.delivery_load
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION logistics.reject_event_parent_scope_move();
ALTER TABLE logistics.delivery_load FORCE ROW LEVEL SECURITY;
