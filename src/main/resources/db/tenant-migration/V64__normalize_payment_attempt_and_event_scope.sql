-- Payment attempts and signed-provider events retain the original facts and
-- deduplication keys while deriving their Workspace and Tenant from Payment.
ALTER TABLE payments.payment NO FORCE ROW LEVEL SECURITY;
ALTER TABLE payments.payment_attempt NO FORCE ROW LEVEL SECURITY;
ALTER TABLE payments.payment_event NO FORCE ROW LEVEL SECURITY;

ALTER TABLE payments.payment_attempt RENAME TO payment_attempt_record;
DROP POLICY payments_payment_attempt_tenant_workspace_scope ON payments.payment_attempt_record;
ALTER TABLE payments.payment_attempt_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (payment_id) REFERENCES payments.payment(id) ON DELETE CASCADE;
CREATE POLICY payment_attempt_parent_scope ON payments.payment_attempt_record USING (
    EXISTS (SELECT 1 FROM payments.payment p WHERE p.id=payment_attempt_record.payment_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW payments.payment_attempt WITH (security_invoker=true) AS
SELECT a.id,
    (SELECT p.tenant_id FROM payments.payment p WHERE p.id=a.payment_id) AS tenant_id,
    (SELECT p.workspace_id FROM payments.payment p WHERE p.id=a.payment_id) AS workspace_id,
    a.payment_id,a.attempt_number,a.status,a.provider_reference,a.failure_code,a.failure_detail,a.created_at
FROM payments.payment_attempt_record a;
CREATE FUNCTION payments.insert_scoped_payment_attempt()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM payments.payment p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.payment_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Payment attempt must belong to the owning scope';
    END IF;
    INSERT INTO payments.payment_attempt_record
        (id,payment_id,attempt_number,status,provider_reference,failure_code,failure_detail,created_at)
    VALUES (NEW.id,NEW.payment_id,NEW.attempt_number,NEW.status,NEW.provider_reference,NEW.failure_code,NEW.failure_detail,NEW.created_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_payment_attempt INSTEAD OF INSERT ON payments.payment_attempt
    FOR EACH ROW EXECUTE FUNCTION payments.insert_scoped_payment_attempt();
REVOKE ALL ON FUNCTION payments.insert_scoped_payment_attempt() FROM PUBLIC;
REVOKE ALL ON payments.payment_attempt FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON payments.payment_attempt TO nexa_runtime;
-- The callback worker's restricted column grants stay on the renamed
-- physical record. It must not receive full metadata through this view.
ALTER TABLE payments.payment_attempt_record FORCE ROW LEVEL SECURITY;

ALTER TABLE payments.payment_event RENAME TO payment_event_record;
DROP POLICY payment_event_tenant_workspace_scope ON payments.payment_event_record;
ALTER TABLE payments.payment_event_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (payment_id) REFERENCES payments.payment(id) ON DELETE CASCADE;
CREATE INDEX ix_payment_event_parent_time ON payments.payment_event_record (payment_id,occurred_at DESC,id);
CREATE POLICY payment_event_parent_scope ON payments.payment_event_record USING (
    EXISTS (SELECT 1 FROM payments.payment p WHERE p.id=payment_event_record.payment_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW payments.payment_event WITH (security_invoker=true) AS
SELECT e.id,
    (SELECT p.tenant_id FROM payments.payment p WHERE p.id=e.payment_id) AS tenant_id,
    (SELECT p.workspace_id FROM payments.payment p WHERE p.id=e.payment_id) AS workspace_id,
    e.payment_id,e.event_type,e.event_key,e.occurred_at
FROM payments.payment_event_record e;
CREATE FUNCTION payments.insert_scoped_payment_event()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM payments.payment p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.payment_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Payment event must belong to the owning scope';
    END IF;
    INSERT INTO payments.payment_event_record (id,payment_id,event_type,event_key,occurred_at)
    VALUES (NEW.id,NEW.payment_id,NEW.event_type,NEW.event_key,NEW.occurred_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_payment_event INSTEAD OF INSERT ON payments.payment_event
    FOR EACH ROW EXECUTE FUNCTION payments.insert_scoped_payment_event();
REVOKE ALL ON FUNCTION payments.insert_scoped_payment_event() FROM PUBLIC;
REVOKE ALL ON payments.payment_event FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON payments.payment_event TO nexa_runtime;
-- The callback worker uses its existing restricted event-key grants on
-- the physical record for idempotent INSERT ... ON CONFLICT.
ALTER TABLE payments.payment_event_record FORCE ROW LEVEL SECURITY;

CREATE FUNCTION payments.reject_payment_scope_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Payment identity and owning scope are immutable';
END;
$$;
REVOKE ALL ON FUNCTION payments.reject_payment_scope_move() FROM PUBLIC;
CREATE TRIGGER keep_payment_child_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON payments.payment
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION payments.reject_payment_scope_move();
ALTER TABLE payments.payment FORCE ROW LEVEL SECURITY;
