-- Add the reserved cancellation grant through the prepared one-shot authorization-owner helper.
DO $$
DECLARE
    helper oid := to_regprocedure('tenant_management.apply_v203_sales_order_cancel()');
BEGIN
    IF current_user <> 'nexa_migrator' OR session_user <> current_user
        OR helper IS NULL
        OR NOT EXISTS (
            SELECT 1 FROM pg_proc
             WHERE oid = helper AND prosecdef AND proconfig @> ARRAY['search_path=pg_catalog']
               AND proowner = (SELECT relowner FROM pg_class
                   WHERE oid = 'tenant_management.role_definition'::regclass)
        )
        OR NOT has_function_privilege(current_user, helper, 'EXECUTE') THEN
        RAISE EXCEPTION 'V203 requires its prepared one-shot sales order cancellation helper';
    END IF;
END;
$$;

SELECT tenant_management.apply_v203_sales_order_cancel();

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_proc AS proc
         CROSS JOIN LATERAL aclexplode(coalesce(proc.proacl, acldefault('f', proc.proowner))) AS acl
         WHERE proc.oid = 'tenant_management.apply_v203_sales_order_cancel()'::regprocedure
           AND acl.grantee <> proc.proowner
    ) THEN
        RAISE EXCEPTION 'V203 helper retained a non-owner ACL';
    END IF;
END;
$$;

-- Shared allowlist for discovery and persistence. Only existing grants can be restricted.
CREATE OR REPLACE FUNCTION tenant_management.is_configurable_role_tool(role_code text, permission_key text)
RETURNS boolean LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
SET search_path = pg_catalog
AS $$
    SELECT CASE role_code
        WHEN 'company_owner' THEN permission_key IN (
            'sales.order.cancel',
            'catalog.product.manage', 'catalog.taxonomy.manage', 'catalog.price.manage',
            'catalog.promotion.manage', 'client.address.manage', 'client.credit.configuration.manage',
            'client.credit.manage', 'order_export.read', 'document.download', 'document.generate',
            'document.upload', 'payment.reconcile', 'notification.manage_preferences')
        WHEN 'business_operations_manager' THEN permission_key IN (
            'sales.order.cancel',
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
