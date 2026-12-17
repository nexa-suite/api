CREATE TABLE tenant_management.organization_brand (
    tenant_id uuid PRIMARY KEY,
    logo_png_base64 text NOT NULL CHECK (length(logo_png_base64) BETWEEN 1 AND 87384),
    CONSTRAINT organization_brand_tenant_fk FOREIGN KEY (tenant_id)
        REFERENCES tenant_management.tenant(id) ON DELETE CASCADE
);

ALTER TABLE tenant_management.organization_brand ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_management.organization_brand FORCE ROW LEVEL SECURITY;
CREATE POLICY organization_brand_tenant ON tenant_management.organization_brand TO nexa_runtime
    USING (tenant_id::text = current_setting('app.current_tenant_id', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant_id', true));
GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_management.organization_brand TO nexa_runtime;

SELECT tenant_management.close_v192_organization_brand_reference();
