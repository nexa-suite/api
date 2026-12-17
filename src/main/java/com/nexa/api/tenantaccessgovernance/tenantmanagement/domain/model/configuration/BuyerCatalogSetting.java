package com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.configuration;

/** Tenant publication policy for browsing the Buyer catalog. */
public record BuyerCatalogSetting(boolean enabled, long version) {
    public static final BuyerCatalogSetting DEFAULT = new BuyerCatalogSetting(true, 0);
}
