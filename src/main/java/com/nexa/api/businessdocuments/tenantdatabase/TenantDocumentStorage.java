package com.nexa.api.businessdocuments.tenantdatabase;

import com.nexa.api.businessdocuments.application.port.ObjectStoragePort;

/** Storage capability captured from trusted operator configuration for one verified Tenant/Workspace. */
public interface TenantDocumentStorage extends ObjectStoragePort {
    String resourceName();
    void verifyReadyIO();
}
