package com.nexa.api.businessdocuments.tenantdatabase;

import java.util.UUID;

/** Called only after server authority preflight, outside the Tenant database transaction. */
public interface TenantDocumentStorageResolver {
    TenantDocumentStorage bind(UUID tenantId, UUID workspaceId);
}
