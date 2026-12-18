-- Promotion associations and rule facts derive scope from the Promotion root.
-- Preserve their native keys and validate the scope of every referenced target.
ALTER TABLE catalog_management.promotion_category NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.promotion_product NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.promotion_client_account NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.promotion_rule NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.promotion NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.category NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.client_account NO FORCE ROW LEVEL SECURITY;

ALTER TABLE catalog_management.promotion_category RENAME TO promotion_category_record;
DROP POLICY v102_tenant_workspace_scope ON catalog_management.promotion_category_record;
ALTER TABLE catalog_management.promotion_category_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (promotion_id) REFERENCES catalog_management.promotion (id),
    ADD FOREIGN KEY (category_id) REFERENCES catalog_management.category (id);
CREATE POLICY promotion_category_parent_scope ON catalog_management.promotion_category_record USING (
    EXISTS (SELECT 1 FROM catalog_management.promotion p WHERE p.id=promotion_category_record.promotion_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE FUNCTION catalog_management.validate_promotion_category_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.promotion p
        JOIN catalog_management.category t ON t.id=NEW.category_id
            AND (t.tenant_id,t.workspace_id)=(p.tenant_id,p.workspace_id)
        WHERE p.id=NEW.promotion_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Promotion and target must share a Workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_promotion_category_scope BEFORE INSERT OR UPDATE OF promotion_id, category_id
    ON catalog_management.promotion_category_record FOR EACH ROW EXECUTE FUNCTION catalog_management.validate_promotion_category_scope();
REVOKE ALL ON FUNCTION catalog_management.validate_promotion_category_scope() FROM PUBLIC;
CREATE VIEW catalog_management.promotion_category WITH (security_invoker=true) AS
SELECT p.promotion_id,
       (SELECT r.tenant_id FROM catalog_management.promotion r WHERE r.id=p.promotion_id) tenant_id,
       (SELECT r.workspace_id FROM catalog_management.promotion r WHERE r.id=p.promotion_id) workspace_id,
       p.category_id
FROM catalog_management.promotion_category_record p;
CREATE FUNCTION catalog_management.insert_scoped_promotion_category()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.promotion p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.promotion_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Promotion target does not match its parent scope';
    END IF;
    INSERT INTO catalog_management.promotion_category_record (promotion_id,category_id)
    VALUES (NEW.promotion_id,NEW.category_id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_promotion_category INSTEAD OF INSERT ON catalog_management.promotion_category
    FOR EACH ROW EXECUTE FUNCTION catalog_management.insert_scoped_promotion_category();
REVOKE ALL ON FUNCTION catalog_management.insert_scoped_promotion_category() FROM PUBLIC;
REVOKE ALL ON catalog_management.promotion_category FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON catalog_management.promotion_category TO nexa_runtime;
ALTER TABLE catalog_management.promotion_category_record FORCE ROW LEVEL SECURITY;

ALTER TABLE catalog_management.promotion_product RENAME TO promotion_product_record;
DROP POLICY v102_tenant_workspace_scope ON catalog_management.promotion_product_record;
ALTER TABLE catalog_management.promotion_product_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (promotion_id) REFERENCES catalog_management.promotion (id),
    ADD FOREIGN KEY (product_id) REFERENCES catalog_management.product (id);
CREATE POLICY promotion_product_parent_scope ON catalog_management.promotion_product_record USING (
    EXISTS (SELECT 1 FROM catalog_management.promotion p WHERE p.id=promotion_product_record.promotion_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE FUNCTION catalog_management.validate_promotion_product_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.promotion p
        JOIN catalog_management.product t ON t.id=NEW.product_id
            AND (t.tenant_id,t.workspace_id)=(p.tenant_id,p.workspace_id)
        WHERE p.id=NEW.promotion_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Promotion and target must share a Workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_promotion_product_scope BEFORE INSERT OR UPDATE OF promotion_id, product_id
    ON catalog_management.promotion_product_record FOR EACH ROW EXECUTE FUNCTION catalog_management.validate_promotion_product_scope();
REVOKE ALL ON FUNCTION catalog_management.validate_promotion_product_scope() FROM PUBLIC;
CREATE VIEW catalog_management.promotion_product WITH (security_invoker=true) AS
SELECT p.promotion_id,
       (SELECT r.tenant_id FROM catalog_management.promotion r WHERE r.id=p.promotion_id) tenant_id,
       (SELECT r.workspace_id FROM catalog_management.promotion r WHERE r.id=p.promotion_id) workspace_id,
       p.product_id
FROM catalog_management.promotion_product_record p;
CREATE FUNCTION catalog_management.insert_scoped_promotion_product()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.promotion p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.promotion_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Promotion target does not match its parent scope';
    END IF;
    INSERT INTO catalog_management.promotion_product_record (promotion_id,product_id)
    VALUES (NEW.promotion_id,NEW.product_id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_promotion_product INSTEAD OF INSERT ON catalog_management.promotion_product
    FOR EACH ROW EXECUTE FUNCTION catalog_management.insert_scoped_promotion_product();
REVOKE ALL ON FUNCTION catalog_management.insert_scoped_promotion_product() FROM PUBLIC;
REVOKE ALL ON catalog_management.promotion_product FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON catalog_management.promotion_product TO nexa_runtime;
ALTER TABLE catalog_management.promotion_product_record FORCE ROW LEVEL SECURITY;

ALTER TABLE catalog_management.promotion_client_account RENAME TO promotion_client_account_record;
DROP POLICY v102_tenant_workspace_scope ON catalog_management.promotion_client_account_record;
ALTER TABLE catalog_management.promotion_client_account_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (promotion_id) REFERENCES catalog_management.promotion (id),
    ADD FOREIGN KEY (client_account_id) REFERENCES sales.client_account (id);
CREATE POLICY promotion_client_account_parent_scope ON catalog_management.promotion_client_account_record USING (
    EXISTS (SELECT 1 FROM catalog_management.promotion p WHERE p.id=promotion_client_account_record.promotion_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE FUNCTION catalog_management.validate_promotion_client_account_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.promotion p
        JOIN sales.client_account t ON t.id=NEW.client_account_id
            AND (t.tenant_id,t.workspace_id)=(p.tenant_id,p.workspace_id)
        WHERE p.id=NEW.promotion_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Promotion and target must share a Workspace';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_promotion_client_account_scope BEFORE INSERT OR UPDATE OF promotion_id, client_account_id
    ON catalog_management.promotion_client_account_record FOR EACH ROW EXECUTE FUNCTION catalog_management.validate_promotion_client_account_scope();
REVOKE ALL ON FUNCTION catalog_management.validate_promotion_client_account_scope() FROM PUBLIC;
CREATE VIEW catalog_management.promotion_client_account WITH (security_invoker=true) AS
SELECT p.promotion_id,
       (SELECT r.tenant_id FROM catalog_management.promotion r WHERE r.id=p.promotion_id) tenant_id,
       (SELECT r.workspace_id FROM catalog_management.promotion r WHERE r.id=p.promotion_id) workspace_id,
       p.client_account_id
FROM catalog_management.promotion_client_account_record p;
CREATE FUNCTION catalog_management.insert_scoped_promotion_client_account()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.promotion p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.promotion_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Promotion target does not match its parent scope';
    END IF;
    INSERT INTO catalog_management.promotion_client_account_record (promotion_id,client_account_id)
    VALUES (NEW.promotion_id,NEW.client_account_id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_promotion_client_account INSTEAD OF INSERT ON catalog_management.promotion_client_account
    FOR EACH ROW EXECUTE FUNCTION catalog_management.insert_scoped_promotion_client_account();
REVOKE ALL ON FUNCTION catalog_management.insert_scoped_promotion_client_account() FROM PUBLIC;
REVOKE ALL ON catalog_management.promotion_client_account FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON catalog_management.promotion_client_account TO nexa_runtime;
ALTER TABLE catalog_management.promotion_client_account_record FORCE ROW LEVEL SECURITY;

ALTER TABLE catalog_management.promotion_rule RENAME TO promotion_rule_record;
DROP POLICY v102_tenant_workspace_scope ON catalog_management.promotion_rule_record;
ALTER TABLE catalog_management.promotion_rule_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (promotion_id) REFERENCES catalog_management.promotion (id);
CREATE POLICY promotion_rule_parent_scope ON catalog_management.promotion_rule_record USING (
    EXISTS (SELECT 1 FROM catalog_management.promotion p WHERE p.id=promotion_rule_record.promotion_id
        AND p.tenant_id::text=current_setting('app.current_tenant_id',true)
        AND p.workspace_id::text=current_setting('app.current_workspace_id',true))
);
CREATE VIEW catalog_management.promotion_rule WITH (security_invoker=true) AS
SELECT p.id,p.promotion_id,
       (SELECT r.tenant_id FROM catalog_management.promotion r WHERE r.id=p.promotion_id) tenant_id,
       (SELECT r.workspace_id FROM catalog_management.promotion r WHERE r.id=p.promotion_id) workspace_id,
       p.rule_type,p.rule_value
FROM catalog_management.promotion_rule_record p;
CREATE FUNCTION catalog_management.insert_scoped_promotion_rule()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.promotion p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.promotion_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Promotion target does not match its parent scope';
    END IF;
    INSERT INTO catalog_management.promotion_rule_record (id,promotion_id,rule_type,rule_value)
    VALUES (NEW.id,NEW.promotion_id,NEW.rule_type,NEW.rule_value);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_promotion_rule INSTEAD OF INSERT ON catalog_management.promotion_rule
    FOR EACH ROW EXECUTE FUNCTION catalog_management.insert_scoped_promotion_rule();
REVOKE ALL ON FUNCTION catalog_management.insert_scoped_promotion_rule() FROM PUBLIC;
REVOKE ALL ON catalog_management.promotion_rule FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE,DELETE ON catalog_management.promotion_rule TO nexa_runtime;
ALTER TABLE catalog_management.promotion_rule_record FORCE ROW LEVEL SECURITY;

-- Category and legacy product identifiers retain their original scope after linking.
CREATE TRIGGER keep_promotion_category_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON catalog_management.category
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION catalog_management.reject_catalog_parent_scope_move();
CREATE TRIGGER keep_promotion_product_scope BEFORE UPDATE OF id,tenant_id,workspace_id ON catalog_management.product
    FOR EACH ROW WHEN ((OLD.id,OLD.tenant_id,OLD.workspace_id) IS DISTINCT FROM (NEW.id,NEW.tenant_id,NEW.workspace_id))
    EXECUTE FUNCTION catalog_management.reject_catalog_parent_scope_move();
ALTER TABLE catalog_management.promotion FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.category FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.client_account FORCE ROW LEVEL SECURITY;
