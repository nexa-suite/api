-- Each family has one scope. Preserve image identity, order and replay keys
-- within that family without storing another copy of its scope on every image.
DROP POLICY product_family_image_scope ON catalog_management.product_family_image;

ALTER TABLE catalog_management.product_family_image
    DROP COLUMN tenant_id,
    DROP COLUMN workspace_id,
    ADD PRIMARY KEY (family_id, id),
    ADD UNIQUE (family_id, sort_order),
    ADD UNIQUE (family_id, command_key_sha256),
    ADD FOREIGN KEY (family_id) REFERENCES catalog_management.product_family (id) ON DELETE CASCADE;

CREATE POLICY product_family_image_scope ON catalog_management.product_family_image USING (
    EXISTS (
        SELECT 1 FROM catalog_management.product_family family
        WHERE family.id = product_family_image.family_id
          AND family.tenant_id::text = current_setting('app.current_tenant_id', true)
          AND family.workspace_id::text = current_setting('app.current_workspace_id', true)
    )
);
