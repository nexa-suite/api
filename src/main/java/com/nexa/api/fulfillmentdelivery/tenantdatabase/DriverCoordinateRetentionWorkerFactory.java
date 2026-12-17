package com.nexa.api.fulfillmentdelivery.tenantdatabase;

import org.springframework.jdbc.core.JdbcTemplate;

@org.springframework.modulith.NamedInterface(value = "fulfillment-tenant-composition", propagate = false)
public interface DriverCoordinateRetentionWorkerFactory {
    DriverCoordinateRetentionWorker bindTo(JdbcTemplate tenantJdbc);
}
