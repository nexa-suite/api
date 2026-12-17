CREATE TABLE tenant_management.workspace_sales_supervision (
    tenant_id UUID NOT NULL,
    workspace_id UUID NOT NULL,
    sales_membership_id UUID NOT NULL,
    bom_membership_id UUID NOT NULL,
    sales_membership_version BIGINT NOT NULL,
    bom_membership_version BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, workspace_id, sales_membership_id),
    CHECK (sales_membership_id <> bom_membership_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES tenant_management.workspace (tenant_id, id),
    FOREIGN KEY (workspace_id, sales_membership_id) REFERENCES tenant_management.workspace_membership (workspace_id, id),
    FOREIGN KEY (workspace_id, bom_membership_id) REFERENCES tenant_management.workspace_membership (workspace_id, id)
);

CREATE INDEX idx_workspace_sales_supervision_bom ON tenant_management.workspace_sales_supervision
    (tenant_id, workspace_id, bom_membership_id);

ALTER TABLE tenant_management.workspace_sales_supervision ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_management.workspace_sales_supervision FORCE ROW LEVEL SECURITY;
CREATE POLICY workspace_sales_supervision_scope ON tenant_management.workspace_sales_supervision
    USING (tenant_id::text = current_setting('app.current_tenant_id', true)
        AND workspace_id::text = current_setting('app.current_workspace_id', true));

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexa_runtime') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_management.workspace_sales_supervision TO nexa_runtime;
    END IF;
END;
$$;
