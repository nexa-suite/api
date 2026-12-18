-- Catalog associations inherit scope from the owning price list or promotion.
-- SKU compatibility remains an independent invariant of each association.
ALTER TABLE catalog_management.price_list_item NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.promotion_sku NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.price_list NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.promotion NO FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku NO FORCE ROW LEVEL SECURITY;

ALTER TABLE catalog_management.price_list_item RENAME TO price_list_item_record;
ALTER TABLE catalog_management.promotion_sku RENAME TO promotion_sku_record;
DROP POLICY v107_price_list_item_scope ON catalog_management.price_list_item_record;
DROP POLICY v102_tenant_workspace_scope ON catalog_management.promotion_sku_record;
ALTER TABLE catalog_management.price_list_item_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (price_list_id) REFERENCES catalog_management.price_list (price_list_id),
    ADD FOREIGN KEY (sku_id) REFERENCES catalog_management.sellable_sku (id);
ALTER TABLE catalog_management.promotion_sku_record DROP COLUMN tenant_id, DROP COLUMN workspace_id,
    ADD FOREIGN KEY (promotion_id) REFERENCES catalog_management.promotion (id) ON DELETE CASCADE,
    ADD FOREIGN KEY (sku_id) REFERENCES catalog_management.sellable_sku (id) ON DELETE CASCADE;
CREATE INDEX ix_price_list_item_sku_v56 ON catalog_management.price_list_item_record (sku_id, price_list_id);
CREATE INDEX ix_promotion_sku_v56 ON catalog_management.promotion_sku_record (sku_id, promotion_id);

CREATE POLICY price_list_item_parent_scope ON catalog_management.price_list_item_record USING (
    EXISTS (SELECT 1 FROM catalog_management.price_list p WHERE p.price_list_id = price_list_item_record.price_list_id
        AND p.tenant_id::text = current_setting('app.current_tenant_id', true)
        AND p.workspace_id::text = current_setting('app.current_workspace_id', true))
);
CREATE POLICY promotion_sku_parent_scope ON catalog_management.promotion_sku_record USING (
    EXISTS (SELECT 1 FROM catalog_management.promotion p WHERE p.id = promotion_sku_record.promotion_id
        AND p.tenant_id::text = current_setting('app.current_tenant_id', true)
        AND p.workspace_id::text = current_setting('app.current_workspace_id', true))
);
CREATE FUNCTION catalog_management.validate_price_list_item_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.price_list p
        JOIN catalog_management.sellable_sku s ON s.id = NEW.sku_id
            AND (s.tenant_id, s.workspace_id) = (p.tenant_id, p.workspace_id)
        WHERE p.price_list_id = NEW.price_list_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Price list and SKU do not share the same scope';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_price_list_item_scope BEFORE INSERT OR UPDATE OF price_list_id, sku_id
    ON catalog_management.price_list_item_record FOR EACH ROW EXECUTE FUNCTION catalog_management.validate_price_list_item_scope();

CREATE FUNCTION catalog_management.validate_promotion_sku_scope()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.promotion p
        JOIN catalog_management.sellable_sku s ON s.id = NEW.sku_id
            AND (s.tenant_id, s.workspace_id) = (p.tenant_id, p.workspace_id)
        WHERE p.id = NEW.promotion_id) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Promotion and SKU do not share the same scope';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER validate_promotion_sku_scope BEFORE INSERT OR UPDATE OF promotion_id, sku_id
    ON catalog_management.promotion_sku_record FOR EACH ROW EXECUTE FUNCTION catalog_management.validate_promotion_sku_scope();

-- Scope is part of the owning roots' identity. A parent move would change
-- the scope of its associations without writing them.
CREATE FUNCTION catalog_management.reject_catalog_parent_scope_move()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Catalog parent scope is immutable';
END;
$$;
CREATE TRIGGER keep_price_list_scope BEFORE UPDATE OF tenant_id, workspace_id ON catalog_management.price_list
    FOR EACH ROW WHEN ((OLD.tenant_id, OLD.workspace_id) IS DISTINCT FROM (NEW.tenant_id, NEW.workspace_id))
    EXECUTE FUNCTION catalog_management.reject_catalog_parent_scope_move();
CREATE TRIGGER keep_promotion_scope BEFORE UPDATE OF tenant_id, workspace_id ON catalog_management.promotion
    FOR EACH ROW WHEN ((OLD.tenant_id, OLD.workspace_id) IS DISTINCT FROM (NEW.tenant_id, NEW.workspace_id))
    EXECUTE FUNCTION catalog_management.reject_catalog_parent_scope_move();

CREATE VIEW catalog_management.price_list_item WITH (security_invoker=true) AS
SELECT i.item_id,
       (SELECT p.tenant_id FROM catalog_management.price_list p WHERE p.price_list_id=i.price_list_id) tenant_id,
       (SELECT p.workspace_id FROM catalog_management.price_list p WHERE p.price_list_id=i.price_list_id) workspace_id,
       i.price_list_id, i.sku_id, i.unit_price, i.currency, i.valid_from, i.valid_to
FROM catalog_management.price_list_item_record i;
CREATE VIEW catalog_management.promotion_sku WITH (security_invoker=true) AS
SELECT i.promotion_id,
       (SELECT p.tenant_id FROM catalog_management.promotion p WHERE p.id=i.promotion_id) tenant_id,
       (SELECT p.workspace_id FROM catalog_management.promotion p WHERE p.id=i.promotion_id) workspace_id,
       i.sku_id
FROM catalog_management.promotion_sku_record i;

CREATE FUNCTION catalog_management.insert_scoped_price_list_item()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.price_list p
        WHERE (p.price_list_id,p.tenant_id,p.workspace_id)=(NEW.price_list_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Price list does not match the supplied scope';
    END IF;
    INSERT INTO catalog_management.price_list_item_record
        (item_id,price_list_id,sku_id,unit_price,currency,valid_from,valid_to)
    VALUES (NEW.item_id,NEW.price_list_id,NEW.sku_id,NEW.unit_price,NEW.currency,NEW.valid_from,NEW.valid_to);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_price_list_item INSTEAD OF INSERT ON catalog_management.price_list_item
    FOR EACH ROW EXECUTE FUNCTION catalog_management.insert_scoped_price_list_item();

CREATE FUNCTION catalog_management.insert_scoped_promotion_sku()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM catalog_management.promotion p
        WHERE (p.id,p.tenant_id,p.workspace_id)=(NEW.promotion_id,NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Promotion does not match the supplied scope';
    END IF;
    INSERT INTO catalog_management.promotion_sku_record (promotion_id,sku_id)
    VALUES (NEW.promotion_id,NEW.sku_id) ON CONFLICT (promotion_id,sku_id) DO NOTHING;
    IF NOT FOUND THEN RETURN NULL; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_promotion_sku INSTEAD OF INSERT ON catalog_management.promotion_sku
    FOR EACH ROW EXECUTE FUNCTION catalog_management.insert_scoped_promotion_sku();

REVOKE ALL ON FUNCTION catalog_management.validate_price_list_item_scope(), catalog_management.validate_promotion_sku_scope(),
    catalog_management.reject_catalog_parent_scope_move(), catalog_management.insert_scoped_price_list_item(),
    catalog_management.insert_scoped_promotion_sku() FROM PUBLIC;
REVOKE ALL ON catalog_management.price_list_item, catalog_management.promotion_sku FROM PUBLIC, nexa_runtime;
GRANT SELECT ON catalog_management.price_list_item TO nexa_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON catalog_management.promotion_sku TO nexa_runtime;

ALTER TABLE catalog_management.price_list_item_record FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.promotion_sku_record FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.price_list FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.promotion FORCE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.sellable_sku FORCE ROW LEVEL SECURITY;
