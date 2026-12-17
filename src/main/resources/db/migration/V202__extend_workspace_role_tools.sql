-- Shared allowlist for discovery and persistence. Only existing grants can be restricted.
CREATE FUNCTION tenant_management.is_configurable_role_tool(role_code text, permission_key text)
RETURNS boolean LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
SET search_path = pg_catalog
AS $$
    SELECT CASE role_code
        WHEN 'company_owner' THEN permission_key IN (
            'catalog.product.manage', 'catalog.taxonomy.manage', 'catalog.price.manage',
            'catalog.promotion.manage', 'client.address.manage', 'client.credit.configuration.manage',
            'client.credit.manage', 'order_export.read', 'document.download', 'document.generate',
            'document.upload', 'payment.reconcile', 'notification.manage_preferences')
        WHEN 'business_operations_manager' THEN permission_key IN (
            'catalog.product.manage', 'catalog.taxonomy.manage', 'catalog.price.manage',
            'client.credit.configuration.manage', 'payment.reconcile',
            'sales.order.supervised.read', 'sales.purchase_request.supervised.read',
            'inventory.temperature.audit.read', 'delivery.exception.coordinate',
            'notification.manage_preferences')
        WHEN 'sales' THEN permission_key IN (
            'catalog.read', 'order_export.read', 'client.address.manage', 'client.credit.configuration.manage',
            'sales.order.create_manual', 'document.download', 'payment.read')
        WHEN 'warehouse' THEN permission_key IN (
            'catalog.read', 'inventory.receive', 'inventory.adjust', 'inventory.waste', 'document.upload')
        WHEN 'dispatch' THEN permission_key = 'document.read'
        ELSE false
    END
$$;

REVOKE ALL ON FUNCTION tenant_management.is_configurable_role_tool(text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenant_management.is_configurable_role_tool(text, text) TO nexa_runtime;

ALTER TABLE tenant_management.disabled_role_tool
    DROP CONSTRAINT disabled_role_tool_check,
    ADD CONSTRAINT configurable_role_tool CHECK (
        tenant_management.is_configurable_role_tool(role_code, permission_key)
    );
