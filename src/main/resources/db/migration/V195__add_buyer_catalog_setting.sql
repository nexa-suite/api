CREATE TABLE tenant_management.buyer_catalog_setting (
    tenant_id uuid PRIMARY KEY,
    enabled boolean NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    CONSTRAINT buyer_catalog_setting_tenant_fk
        FOREIGN KEY (tenant_id) REFERENCES tenant_management.tenant(id) ON DELETE CASCADE
);

ALTER TABLE tenant_management.buyer_catalog_setting ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_management.buyer_catalog_setting FORCE ROW LEVEL SECURITY;
CREATE POLICY buyer_catalog_setting_tenant ON tenant_management.buyer_catalog_setting TO nexa_runtime
    USING (tenant_id::text = current_setting('app.current_tenant_id', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant_id', true));
GRANT SELECT, INSERT, UPDATE ON tenant_management.buyer_catalog_setting TO nexa_runtime;

SELECT tenant_management.close_v195_buyer_catalog_tenant_reference();
