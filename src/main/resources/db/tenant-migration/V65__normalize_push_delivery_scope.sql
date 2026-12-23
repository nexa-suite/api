-- Push delivery claims and append-only attempts inherit the owning scope
-- from their subscription. Keep the legacy SQL projection and worker grants.
ALTER TABLE notifications.push_subscription NO FORCE ROW LEVEL SECURITY;
ALTER TABLE notifications.push_delivery_claim NO FORCE ROW LEVEL SECURITY;
ALTER TABLE notifications.push_delivery_attempt NO FORCE ROW LEVEL SECURITY;

ALTER TABLE notifications.push_delivery_claim RENAME TO push_delivery_claim_record;
DROP POLICY v17_push_delivery_claim_scope ON notifications.push_delivery_claim_record;
ALTER TABLE notifications.push_delivery_claim_record
    DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD CONSTRAINT pk_push_delivery_claim PRIMARY KEY (subscription_id,event_id),
    ADD CONSTRAINT fk_push_delivery_claim_subscription FOREIGN KEY (subscription_id)
        REFERENCES notifications.push_subscription(id);
CREATE POLICY v17_push_delivery_claim_scope ON notifications.push_delivery_claim_record
    USING (EXISTS (SELECT 1 FROM notifications.push_subscription s
        WHERE s.id=push_delivery_claim_record.subscription_id
        AND s.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND s.workspace_id::text=current_setting('app.current_workspace_id',true)))
    WITH CHECK (EXISTS (SELECT 1 FROM notifications.push_subscription s
        WHERE s.id=push_delivery_claim_record.subscription_id
        AND s.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND s.workspace_id::text=current_setting('app.current_workspace_id',true)));

CREATE VIEW notifications.push_delivery_claim WITH (security_invoker=true) AS
SELECT (SELECT s.tenant_id FROM notifications.push_subscription s WHERE s.id=c.subscription_id) AS tenant_id,
    (SELECT s.workspace_id FROM notifications.push_subscription s WHERE s.id=c.subscription_id) AS workspace_id,
    c.subscription_id,c.event_id,c.delivery_key,c.status,c.claim_token,c.lease_until,c.created_at,c.updated_at
FROM notifications.push_delivery_claim_record c;

CREATE FUNCTION notifications.insert_scoped_push_delivery_claim()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM notifications.push_subscription s
        WHERE (s.id,s.tenant_id,s.workspace_id)=(NEW.subscription_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Push claim must belong to the subscription scope';
    END IF;
    INSERT INTO notifications.push_delivery_claim_record
        (subscription_id,event_id,delivery_key,status,claim_token,lease_until,created_at,updated_at)
    VALUES (NEW.subscription_id,NEW.event_id,NEW.delivery_key,NEW.status,NEW.claim_token,
        NEW.lease_until,NEW.created_at,NEW.updated_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_push_delivery_claim INSTEAD OF INSERT ON notifications.push_delivery_claim
    FOR EACH ROW EXECUTE FUNCTION notifications.insert_scoped_push_delivery_claim();
REVOKE ALL ON FUNCTION notifications.insert_scoped_push_delivery_claim() FROM PUBLIC;
REVOKE ALL ON notifications.push_delivery_claim FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON notifications.push_delivery_claim TO nexa_runtime;
ALTER TABLE notifications.push_delivery_claim_record FORCE ROW LEVEL SECURITY;

ALTER TABLE notifications.push_delivery_attempt RENAME TO push_delivery_attempt_record;
DROP POLICY v17_push_delivery_attempt_scope ON notifications.push_delivery_attempt_record;
ALTER TABLE notifications.push_delivery_attempt_record
    DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD CONSTRAINT fk_push_attempt_subscription FOREIGN KEY (subscription_id)
        REFERENCES notifications.push_subscription(id);
CREATE UNIQUE INDEX uq_push_attempt_delivery ON notifications.push_delivery_attempt_record
    (subscription_id,event_id,attempt_number);
CREATE INDEX ix_push_attempt_event ON notifications.push_delivery_attempt_record
    (subscription_id,event_id,created_at);
CREATE POLICY v17_push_delivery_attempt_scope ON notifications.push_delivery_attempt_record
    USING (EXISTS (SELECT 1 FROM notifications.push_subscription s
        WHERE s.id=push_delivery_attempt_record.subscription_id
        AND s.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND s.workspace_id::text=current_setting('app.current_workspace_id',true)))
    WITH CHECK (EXISTS (SELECT 1 FROM notifications.push_subscription s
        WHERE s.id=push_delivery_attempt_record.subscription_id
        AND s.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND s.workspace_id::text=current_setting('app.current_workspace_id',true)));
CREATE VIEW notifications.push_delivery_attempt WITH (security_invoker=true) AS
SELECT a.id,
    (SELECT s.tenant_id FROM notifications.push_subscription s WHERE s.id=a.subscription_id) AS tenant_id,
    (SELECT s.workspace_id FROM notifications.push_subscription s WHERE s.id=a.subscription_id) AS workspace_id,
    a.subscription_id,a.event_id,a.event_type,a.status,a.provider_code,a.error,a.attempt_number,a.created_at
FROM notifications.push_delivery_attempt_record a;

CREATE FUNCTION notifications.insert_scoped_push_delivery_attempt()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM notifications.push_subscription s
        WHERE (s.id,s.tenant_id,s.workspace_id)=(NEW.subscription_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Push attempt must belong to the subscription scope';
    END IF;
    INSERT INTO notifications.push_delivery_attempt_record
        (id,subscription_id,event_id,event_type,status,provider_code,error,attempt_number,created_at)
    VALUES (NEW.id,NEW.subscription_id,NEW.event_id,NEW.event_type,NEW.status,NEW.provider_code,NEW.error,
        COALESCE(NEW.attempt_number,1),NEW.created_at);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_push_delivery_attempt INSTEAD OF INSERT ON notifications.push_delivery_attempt
    FOR EACH ROW EXECUTE FUNCTION notifications.insert_scoped_push_delivery_attempt();
REVOKE ALL ON FUNCTION notifications.insert_scoped_push_delivery_attempt() FROM PUBLIC;
REVOKE ALL ON notifications.push_delivery_attempt FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON notifications.push_delivery_attempt TO nexa_runtime;
ALTER TABLE notifications.push_delivery_attempt_record FORCE ROW LEVEL SECURITY;

CREATE FUNCTION notifications.reject_push_subscription_scope_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Push subscription identity and scope are immutable';
END;
$$;
REVOKE ALL ON FUNCTION notifications.reject_push_subscription_scope_move() FROM PUBLIC;
CREATE TRIGGER keep_push_subscription_delivery_scope BEFORE UPDATE OF id,tenant_id,workspace_id
    ON notifications.push_subscription FOR EACH ROW
    WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION notifications.reject_push_subscription_scope_move();
ALTER TABLE notifications.push_subscription FORCE ROW LEVEL SECURITY;
