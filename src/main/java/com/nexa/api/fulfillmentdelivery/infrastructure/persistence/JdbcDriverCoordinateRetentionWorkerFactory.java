package com.nexa.api.fulfillmentdelivery.infrastructure.persistence;

import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorker;
import com.nexa.api.fulfillmentdelivery.tenantdatabase.DriverCoordinateRetentionWorkerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("!test")
public final class JdbcDriverCoordinateRetentionWorkerFactory implements DriverCoordinateRetentionWorkerFactory {
    @Override
    public DriverCoordinateRetentionWorker bindTo(JdbcTemplate tenantJdbc) {
        return new JdbcDriverCoordinateRetentionWorker(tenantJdbc);
    }
}
