CREATE TABLE tenant_management.workspace_tool_revision (
    tenant_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    PRIMARY KEY (tenant_id, workspace_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES tenant_management.workspace (tenant_id, id) ON DELETE CASCADE
);

CREATE TABLE tenant_management.disabled_role_tool (
    tenant_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    role_code text NOT NULL,
    permission_key text NOT NULL,
    PRIMARY KEY (tenant_id, workspace_id, role_code, permission_key),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES tenant_management.workspace_tool_revision ON DELETE CASCADE,
    CHECK ((role_code IN ('sales','warehouse') AND permission_key='catalog.read')
        OR (role_code IN ('sales','company_owner') AND permission_key='order_export.read'))
);

ALTER TABLE tenant_management.workspace_tool_revision ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_management.workspace_tool_revision FORCE ROW LEVEL SECURITY;
CREATE POLICY workspace_tool_revision_scope ON tenant_management.workspace_tool_revision TO nexa_runtime
    USING (tenant_id::text = current_setting('app.current_tenant_id', true)
       AND workspace_id::text = current_setting('app.current_workspace_id', true));
ALTER TABLE tenant_management.disabled_role_tool ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_management.disabled_role_tool FORCE ROW LEVEL SECURITY;
CREATE POLICY disabled_role_tool_scope ON tenant_management.disabled_role_tool TO nexa_runtime
    USING (tenant_id::text = current_setting('app.current_tenant_id', true)
       AND workspace_id::text = current_setting('app.current_workspace_id', true));
GRANT SELECT, INSERT, UPDATE (version) ON tenant_management.workspace_tool_revision TO nexa_runtime;
GRANT SELECT, INSERT, DELETE ON tenant_management.disabled_role_tool TO nexa_runtime;
