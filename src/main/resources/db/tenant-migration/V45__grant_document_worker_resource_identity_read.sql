-- Resource binding verification must read scoped identity metadata before worker IO.
-- Existing forced Tenant/Workspace RLS remains in force; object bytes and content metadata stay private.
GRANT SELECT (object_key, tenant_id, workspace_id, bucket_name)
    ON business_documents.object_storage_object TO nexa_business_documents_worker;
