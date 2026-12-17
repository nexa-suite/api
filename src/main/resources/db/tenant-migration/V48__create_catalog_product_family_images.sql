CREATE TABLE catalog_management.product_family_image (
    tenant_id UUID NOT NULL,
    workspace_id UUID NOT NULL,
    family_id UUID NOT NULL,
    id UUID NOT NULL,
    sort_order BIGINT NOT NULL CHECK (sort_order > 0),
    content_type VARCHAR(16) NOT NULL CHECK (content_type IN ('image/jpeg', 'image/png')),
    alt_text VARCHAR(160) NOT NULL,
    image_bytes BYTEA,
    command_key_sha256 VARCHAR(64) NOT NULL CHECK (command_key_sha256 ~ '^[0-9a-f]{64}$'),
    request_sha256 VARCHAR(64) NOT NULL CHECK (request_sha256 ~ '^[0-9a-f]{64}$'),
    removed_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, workspace_id, family_id, id),
    UNIQUE (tenant_id, workspace_id, family_id, sort_order),
    UNIQUE (tenant_id, workspace_id, family_id, command_key_sha256),
    FOREIGN KEY (tenant_id, workspace_id, family_id)
        REFERENCES catalog_management.product_family (tenant_id, workspace_id, id)
        ON DELETE CASCADE,
    CHECK ((removed_at IS NULL AND image_bytes IS NOT NULL AND octet_length(image_bytes) BETWEEN 1 AND 1048576)
        OR (removed_at IS NOT NULL AND image_bytes IS NULL))
);

COMMENT ON TABLE catalog_management.product_family_image IS
    'BC-03 tenant-local, bounded product photography. Removed content leaves command replay metadata.';

ALTER TABLE catalog_management.product_family_image ENABLE ROW LEVEL SECURITY;
ALTER TABLE catalog_management.product_family_image FORCE ROW LEVEL SECURITY;

CREATE POLICY product_family_image_scope ON catalog_management.product_family_image
    USING (tenant_id::text = nullif(current_setting('app.current_tenant_id', true), '')
        AND workspace_id::text = nullif(current_setting('app.current_workspace_id', true), ''))
    WITH CHECK (tenant_id::text = nullif(current_setting('app.current_tenant_id', true), '')
        AND workspace_id::text = nullif(current_setting('app.current_workspace_id', true), ''));

REVOKE ALL ON TABLE catalog_management.product_family_image FROM PUBLIC, nexa_runtime;
GRANT SELECT, INSERT ON TABLE catalog_management.product_family_image TO nexa_runtime;
GRANT UPDATE (image_bytes, removed_at) ON TABLE catalog_management.product_family_image TO nexa_runtime;
