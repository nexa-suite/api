-- Keep evidence payloads immutable and derive their delivery scope from the
-- attempt. Locks from these ALTERs keep owner-only validation transactional.
SET row_security = on;
ALTER TABLE logistics.delivery_attempt NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery_active_attempt NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery_handoff_token NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.buyer_receipt_fact NO FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.proof_of_delivery NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.client_account NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.client_account_membership NO FORCE ROW LEVEL SECURITY;

ALTER TABLE logistics.delivery_handoff_token RENAME TO delivery_handoff_token_record;
ALTER TABLE logistics.buyer_receipt_fact RENAME TO buyer_receipt_record;

-- Workspace IDs are unique in the local scope anchors. The issuing command
-- is unique across deliveries and attempts within that Workspace.
CREATE TABLE logistics.delivery_handoff_command (
    token_id uuid PRIMARY KEY REFERENCES logistics.delivery_handoff_token_record (id),
    workspace_id uuid NOT NULL REFERENCES nexa_platform.tenant_workspace_scope_anchor (workspace_id),
    issuer_membership_id uuid NOT NULL,
    idempotency_key varchar(160) NOT NULL CHECK (length(btrim(idempotency_key)) > 0),
    UNIQUE (workspace_id, issuer_membership_id, idempotency_key)
);
INSERT INTO logistics.delivery_handoff_command (token_id, workspace_id, issuer_membership_id, idempotency_key)
SELECT id, workspace_id, issuer_membership_id, idempotency_key FROM logistics.delivery_handoff_token_record;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM logistics.proof_of_delivery p
        JOIN logistics.buyer_receipt_record r ON r.id = p.buyer_receipt_fact_id
        WHERE (p.delivery_id = r.delivery_id
                OR (p.delivery_id IS NULL AND EXISTS (
                    SELECT 1 FROM logistics.delivery d WHERE d.id = r.delivery_id
                      AND d.dispatch_order_id = p.dispatch_order_id
                ))) IS NOT TRUE
           OR (p.attempt_id IS NOT NULL AND p.attempt_id <> r.delivery_attempt_id)
    ) THEN
        RAISE EXCEPTION 'V55 found a POD linked to a different delivery or attempt';
    END IF;
END;
$$;

ALTER TABLE logistics.proof_of_delivery DROP CONSTRAINT fk_pod_buyer_receipt_v17;
ALTER TABLE logistics.buyer_receipt_record
    DROP CONSTRAINT fk_buyer_receipt_handoff,
    DROP CONSTRAINT fk_buyer_receipt_handoff_binding;
DROP POLICY v17_handoff_token_scope ON logistics.delivery_handoff_token_record;
DROP POLICY v17_buyer_receipt_scope ON logistics.buyer_receipt_record;

ALTER TABLE logistics.delivery_handoff_token_record
    DROP COLUMN tenant_id,
    DROP COLUMN workspace_id,
    DROP COLUMN delivery_id,
    DROP COLUMN issuer_membership_id,
    DROP COLUMN idempotency_key,
    ADD CONSTRAINT fk_handoff_terminal_attempt FOREIGN KEY (delivery_attempt_id) REFERENCES logistics.delivery_attempt (id),
    ADD CONSTRAINT fk_handoff_active_attempt FOREIGN KEY (delivery_active_attempt_id) REFERENCES logistics.delivery_active_attempt (id),
    ADD CONSTRAINT fk_handoff_customer FOREIGN KEY (customer_account_id) REFERENCES sales.client_account (id),
    ADD CONSTRAINT fk_handoff_command FOREIGN KEY (id) REFERENCES logistics.delivery_handoff_command (token_id)
        DEFERRABLE INITIALLY DEFERRED,
    ADD UNIQUE (id, delivery_attempt_id);
CREATE UNIQUE INDEX uq_handoff_token_active_attempt_v55 ON logistics.delivery_handoff_token_record
    (COALESCE(delivery_attempt_id, delivery_active_attempt_id)) WHERE status = 'ACTIVE';
CREATE INDEX ix_handoff_token_hash_v55 ON logistics.delivery_handoff_token_record (token_hash);
CREATE INDEX ix_handoff_token_expiry_v55 ON logistics.delivery_handoff_token_record (expires_at);
CREATE INDEX ix_handoff_token_active_attempt_lookup_v55 ON logistics.delivery_handoff_token_record (delivery_active_attempt_id);

ALTER TABLE logistics.buyer_receipt_record
    DROP COLUMN tenant_id,
    DROP COLUMN workspace_id,
    DROP COLUMN delivery_id,
    DROP COLUMN customer_account_id,
    ADD CONSTRAINT fk_receipt_attempt FOREIGN KEY (delivery_attempt_id) REFERENCES logistics.delivery_attempt (id),
    ADD CONSTRAINT fk_receipt_token_attempt FOREIGN KEY (handoff_token_id, delivery_attempt_id)
        REFERENCES logistics.delivery_handoff_token_record (id, delivery_attempt_id),
    ADD CONSTRAINT fk_receipt_membership FOREIGN KEY (buyer_membership_id)
        REFERENCES sales.client_account_membership (workspace_membership_id),
    ADD UNIQUE (id, buyer_membership_id),
    ADD UNIQUE (delivery_attempt_id),
    ADD UNIQUE (handoff_token_id),
    ADD UNIQUE (buyer_membership_id, idempotency_key);
ALTER TABLE logistics.proof_of_delivery
    ADD CONSTRAINT fk_pod_buyer_receipt_v17 FOREIGN KEY (buyer_receipt_fact_id, buyer_membership_id)
        REFERENCES logistics.buyer_receipt_record (id, buyer_membership_id);

CREATE FUNCTION logistics.handoff_attempt_scope(terminal_id uuid, active_id uuid)
RETURNS TABLE (tenant_id uuid, workspace_id uuid, delivery_id uuid)
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
    SELECT a.tenant_id, a.workspace_id, a.delivery_id
    FROM logistics.delivery_attempt a WHERE active_id IS NULL AND a.id = terminal_id
    UNION ALL
    SELECT a.tenant_id, a.workspace_id, a.delivery_id
    FROM logistics.delivery_active_attempt a WHERE terminal_id IS NULL AND a.id = active_id
$$;
REVOKE ALL ON FUNCTION logistics.handoff_attempt_scope(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION logistics.handoff_attempt_scope(uuid, uuid) TO nexa_runtime;

CREATE POLICY handoff_attempt_scope ON logistics.delivery_handoff_token_record USING (
    EXISTS (
        SELECT 1 FROM logistics.handoff_attempt_scope(delivery_attempt_id, delivery_active_attempt_id) scope
        WHERE scope.tenant_id::text = current_setting('app.current_tenant_id', true)
          AND scope.workspace_id::text = current_setting('app.current_workspace_id', true)
    )
);
CREATE POLICY buyer_receipt_attempt_scope ON logistics.buyer_receipt_record USING (
    EXISTS (
        SELECT 1 FROM logistics.delivery_attempt a WHERE a.id = buyer_receipt_record.delivery_attempt_id
          AND a.tenant_id::text = current_setting('app.current_tenant_id', true)
          AND a.workspace_id::text = current_setting('app.current_workspace_id', true)
    )
);
ALTER TABLE logistics.delivery_handoff_command ENABLE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery_handoff_command FORCE ROW LEVEL SECURITY;
CREATE POLICY handoff_command_scope ON logistics.delivery_handoff_command USING (
    EXISTS (SELECT 1 FROM logistics.delivery_handoff_token_record t WHERE t.id = delivery_handoff_command.token_id)
);

CREATE FUNCTION logistics.validate_handoff_customer()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM logistics.handoff_attempt_scope(NEW.delivery_attempt_id, NEW.delivery_active_attempt_id) scope
        JOIN sales.client_account c ON c.id = NEW.customer_account_id
            AND (c.tenant_id, c.workspace_id) = (scope.tenant_id, scope.workspace_id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Handoff customer does not belong to the attempt scope';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_handoff_customer BEFORE INSERT ON logistics.delivery_handoff_token_record
    FOR EACH ROW EXECUTE FUNCTION logistics.validate_handoff_customer();

CREATE FUNCTION logistics.validate_handoff_command()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM logistics.delivery_handoff_token_record t
        CROSS JOIN LATERAL logistics.handoff_attempt_scope(t.delivery_attempt_id, t.delivery_active_attempt_id) scope
        WHERE t.id = NEW.token_id AND scope.workspace_id = NEW.workspace_id
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Handoff command does not belong to the attempt workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_handoff_command BEFORE INSERT ON logistics.delivery_handoff_command
    FOR EACH ROW EXECUTE FUNCTION logistics.validate_handoff_command();
CREATE TRIGGER handoff_command_immutable BEFORE UPDATE OR DELETE ON logistics.delivery_handoff_command
    FOR EACH ROW EXECUTE FUNCTION sales.prevent_append_only_mutation();

CREATE OR REPLACE FUNCTION logistics.prevent_delivery_handoff_token_mutation_v188()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'Delivery handoff token binding is immutable'; END IF;
    IF (NEW.id, NEW.customer_account_id, NEW.token_hash, NEW.issued_at, NEW.expires_at, NEW.request_hash, NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.customer_account_id, OLD.token_hash, OLD.issued_at, OLD.expires_at, OLD.request_hash, OLD.created_at) THEN
        RAISE EXCEPTION 'Delivery handoff token binding is immutable';
    END IF;

    IF OLD.delivery_attempt_id IS NULL AND NEW.delivery_attempt_id = OLD.delivery_active_attempt_id
       AND NEW.delivery_active_attempt_id IS NULL
       AND (NEW.status = OLD.status OR (OLD.status = 'ACTIVE' AND NEW.status = 'REPLACED'))
       AND EXISTS (
            SELECT 1 FROM logistics.delivery_attempt terminal
            JOIN logistics.delivery_active_attempt active ON active.id = terminal.id
            WHERE terminal.id = NEW.delivery_attempt_id
              AND (terminal.tenant_id, terminal.workspace_id, terminal.delivery_id)
                  = (active.tenant_id, active.workspace_id, active.delivery_id)
       ) THEN
        RETURN NEW;
    END IF;
    IF (NEW.delivery_attempt_id, NEW.delivery_active_attempt_id)
       IS DISTINCT FROM (OLD.delivery_attempt_id, OLD.delivery_active_attempt_id)
       OR OLD.status <> 'ACTIVE' OR NEW.status NOT IN ('REPLACED', 'EXPIRED', 'CONSUMED') THEN
        RAISE EXCEPTION 'Delivery handoff token lifecycle transition is invalid';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION logistics.validate_receipt_buyer_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM logistics.delivery_handoff_token_record t
        JOIN logistics.delivery_attempt a ON a.id = t.delivery_attempt_id
        JOIN sales.client_account_membership m ON m.client_account_id = t.customer_account_id
            AND (m.tenant_id, m.workspace_id) = (a.tenant_id, a.workspace_id)
        WHERE t.id = NEW.handoff_token_id AND a.id = NEW.delivery_attempt_id
          AND m.workspace_membership_id = NEW.buyer_membership_id
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Buyer membership does not belong to the handoff account and attempt scope';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_receipt_buyer_scope BEFORE INSERT ON logistics.buyer_receipt_record
    FOR EACH ROW EXECUTE FUNCTION logistics.validate_receipt_buyer_scope();

-- Keep scope immutable for the parents whose identities now derive evidence scope.
CREATE FUNCTION logistics.reject_delivery_evidence_parent_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Delivery evidence parent identity and scope are immutable';
END;
$$;
CREATE TRIGGER keep_active_attempt_evidence_scope BEFORE UPDATE OF id, tenant_id, workspace_id, delivery_id
    ON logistics.delivery_active_attempt FOR EACH ROW
    WHEN ((OLD.id, OLD.tenant_id, OLD.workspace_id, OLD.delivery_id)
        IS DISTINCT FROM (NEW.id, NEW.tenant_id, NEW.workspace_id, NEW.delivery_id))
    EXECUTE FUNCTION logistics.reject_delivery_evidence_parent_move();
CREATE TRIGGER keep_delivery_evidence_customer_scope BEFORE UPDATE OF tenant_id, workspace_id
    ON sales.client_account FOR EACH ROW
    WHEN ((OLD.tenant_id, OLD.workspace_id) IS DISTINCT FROM (NEW.tenant_id, NEW.workspace_id))
    EXECUTE FUNCTION logistics.reject_delivery_evidence_parent_move();

CREATE FUNCTION logistics.validate_pod_receipt_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NEW.buyer_receipt_fact_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM logistics.buyer_receipt_record r
        JOIN logistics.delivery_attempt a ON a.id = r.delivery_attempt_id
        JOIN logistics.delivery d ON d.id = a.delivery_id
        WHERE r.id = NEW.buyer_receipt_fact_id AND r.buyer_membership_id = NEW.buyer_membership_id
          AND (a.tenant_id, a.workspace_id) = (NEW.tenant_id, NEW.workspace_id)
          AND (NEW.delivery_id = a.delivery_id
               OR (NEW.delivery_id IS NULL AND NEW.dispatch_order_id = d.dispatch_order_id))
          AND (NEW.attempt_id IS NULL OR NEW.attempt_id = a.id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'POD and Buyer receipt do not share the same scope and delivery attempt';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_pod_receipt_scope
    BEFORE INSERT OR UPDATE OF buyer_receipt_fact_id, buyer_membership_id, tenant_id, workspace_id,
        delivery_id, attempt_id, dispatch_order_id ON logistics.proof_of_delivery
    FOR EACH ROW EXECUTE FUNCTION logistics.validate_pod_receipt_scope();

-- Existing SQL reads reconstruct the stored V54 interface. Scalar projections
-- keep row locks and lifecycle updates on the underlying token row.
CREATE VIEW logistics.delivery_handoff_token WITH (security_invoker = true) AS
SELECT t.id,
       (SELECT s.tenant_id FROM logistics.handoff_attempt_scope(t.delivery_attempt_id, t.delivery_active_attempt_id) s) tenant_id,
       (SELECT s.workspace_id FROM logistics.handoff_attempt_scope(t.delivery_attempt_id, t.delivery_active_attempt_id) s) workspace_id,
       (SELECT s.delivery_id FROM logistics.handoff_attempt_scope(t.delivery_attempt_id, t.delivery_active_attempt_id) s) delivery_id,
       t.delivery_attempt_id, t.customer_account_id, t.token_hash, t.issued_at, t.expires_at,
       (SELECT k.issuer_membership_id FROM logistics.delivery_handoff_command k WHERE k.token_id=t.id) issuer_membership_id,
       (SELECT k.idempotency_key FROM logistics.delivery_handoff_command k WHERE k.token_id=t.id) idempotency_key,
       t.request_hash, t.status, t.created_at, t.delivery_active_attempt_id
FROM logistics.delivery_handoff_token_record t;
ALTER VIEW logistics.delivery_handoff_token ALTER COLUMN status SET DEFAULT 'ACTIVE';

CREATE VIEW logistics.buyer_receipt_fact WITH (security_invoker = true) AS
SELECT r.id, a.tenant_id, a.workspace_id, a.delivery_id, r.delivery_attempt_id, t.customer_account_id,
       r.buyer_membership_id, r.handoff_token_id, r.decision, r.driver_delivered_quantity, r.accepted_quantity,
       r.reason, r.occurred_at, r.idempotency_key, r.request_hash
FROM logistics.buyer_receipt_record r
JOIN logistics.delivery_attempt a ON a.id = r.delivery_attempt_id
JOIN logistics.delivery_handoff_token_record t ON t.id = r.handoff_token_id;

CREATE FUNCTION logistics.insert_scoped_handoff_token()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM logistics.handoff_attempt_scope(NEW.delivery_attempt_id, NEW.delivery_active_attempt_id) s
        WHERE (s.tenant_id, s.workspace_id, s.delivery_id) = (NEW.tenant_id, NEW.workspace_id, NEW.delivery_id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Handoff token does not match the supplied delivery and attempt scope';
    END IF;
    INSERT INTO logistics.delivery_handoff_token_record
        (id,delivery_attempt_id,delivery_active_attempt_id,customer_account_id,token_hash,issued_at,expires_at,request_hash,status,created_at)
    VALUES (NEW.id,NEW.delivery_attempt_id,NEW.delivery_active_attempt_id,NEW.customer_account_id,
            NEW.token_hash,NEW.issued_at,NEW.expires_at,NEW.request_hash,NEW.status,NEW.created_at);
    INSERT INTO logistics.delivery_handoff_command (token_id,workspace_id,issuer_membership_id,idempotency_key)
    VALUES (NEW.id,NEW.workspace_id,NEW.issuer_membership_id,NEW.idempotency_key);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_handoff_token INSTEAD OF INSERT ON logistics.delivery_handoff_token
    FOR EACH ROW EXECUTE FUNCTION logistics.insert_scoped_handoff_token();

CREATE FUNCTION logistics.insert_scoped_buyer_receipt()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM logistics.delivery_attempt a
        JOIN logistics.delivery_handoff_token_record t ON t.delivery_attempt_id = a.id
        WHERE a.id = NEW.delivery_attempt_id AND t.id = NEW.handoff_token_id
          AND (a.tenant_id, a.workspace_id, a.delivery_id, t.customer_account_id)
              = (NEW.tenant_id, NEW.workspace_id, NEW.delivery_id, NEW.customer_account_id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'Buyer receipt does not match the supplied handoff scope';
    END IF;
    INSERT INTO logistics.buyer_receipt_record
        (id,delivery_attempt_id,buyer_membership_id,handoff_token_id,decision,driver_delivered_quantity,
         accepted_quantity,reason,occurred_at,idempotency_key,request_hash)
    VALUES (NEW.id,NEW.delivery_attempt_id,NEW.buyer_membership_id,NEW.handoff_token_id,NEW.decision,
            NEW.driver_delivered_quantity,NEW.accepted_quantity,NEW.reason,NEW.occurred_at,NEW.idempotency_key,NEW.request_hash);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_buyer_receipt INSTEAD OF INSERT ON logistics.buyer_receipt_fact
    FOR EACH ROW EXECUTE FUNCTION logistics.insert_scoped_buyer_receipt();

REVOKE ALL ON FUNCTION logistics.validate_handoff_customer(), logistics.validate_handoff_command(),
    logistics.validate_receipt_buyer_scope(), logistics.validate_pod_receipt_scope(),
    logistics.reject_delivery_evidence_parent_move(), logistics.insert_scoped_handoff_token(),
    logistics.insert_scoped_buyer_receipt() FROM PUBLIC;
REVOKE ALL ON logistics.delivery_handoff_token_record, logistics.delivery_handoff_command,
    logistics.buyer_receipt_record, logistics.delivery_handoff_token, logistics.buyer_receipt_fact FROM PUBLIC, nexa_runtime;
GRANT SELECT, INSERT ON logistics.delivery_handoff_command, logistics.buyer_receipt_record,
    logistics.buyer_receipt_fact TO nexa_runtime;
GRANT SELECT, INSERT, UPDATE (status, delivery_attempt_id, delivery_active_attempt_id)
    ON logistics.delivery_handoff_token_record, logistics.delivery_handoff_token TO nexa_runtime;

ALTER TABLE logistics.delivery_attempt FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery_active_attempt FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.delivery_handoff_token_record FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.buyer_receipt_record FORCE ROW LEVEL SECURITY;
ALTER TABLE logistics.proof_of_delivery FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.client_account FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.client_account_membership FORCE ROW LEVEL SECURITY;
