package com.nexa.api.edge.presentation.internal;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.actuate.endpoint.IndicatedHealthDescriptor;
import org.springframework.boot.health.contributor.Status;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.nexa.api.edge.presentation.internal.InternalConsoleRuntimeHealthController.ServiceState.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InternalConsoleRuntimeHealthControllerTests {
    private static final Instant OBSERVED_AT = Instant.parse("2026-11-01T12:00:00Z");

    @Test
    void reportsTechnicalStateAndOnlyAggregateHttpMetrics() {
        var availability = mock(ApplicationAvailability.class);
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        var health = mock(HealthEndpoint.class);
        var database = mock(IndicatedHealthDescriptor.class);
        when(health.healthForPath("db")).thenReturn(database);
        when(database.getStatus()).thenReturn(Status.OUT_OF_SERVICE);

        var metrics = new SimpleMeterRegistry();
        try {
            Timer.builder("http.server.requests").tags("status", "200", "uri", "/private")
                    .register(metrics).record(20, TimeUnit.MILLISECONDS);
            Timer.builder("http.server.requests").tags("status", "503", "uri", "/another")
                    .register(metrics).record(10, TimeUnit.MILLISECONDS);
            Timer.builder("http.server.requests").tag("status", "UNKNOWN")
                    .register(metrics).record(1, TimeUnit.MILLISECONDS);
            Timer.builder("another.metric").tag("status", "500")
                    .register(metrics).record(5, TimeUnit.MILLISECONDS);

            var response = controller(availability, Map.of("health", health, "metrics", metrics)).read();
            assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
            assertThat(response.getBody()).isEqualTo(new InternalConsoleRuntimeHealthController.RuntimeHealth(
                    OBSERVED_AT, UP, DOWN, new InternalConsoleRuntimeHealthController.Traffic(2, 1)));
        } finally {
            metrics.close();
        }
    }

    @Test
    void treatsMissingChecksAsUnknownAndUnmeasuredTrafficAsAbsent() {
        var availability = mock(ApplicationAvailability.class);
        when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC);
        var response = controller(availability, Map.of()).read();
        assertThat(response.getBody()).isEqualTo(new InternalConsoleRuntimeHealthController.RuntimeHealth(
                OBSERVED_AT, DOWN, UNKNOWN, null));
    }

    private static InternalConsoleRuntimeHealthController controller(ApplicationAvailability availability,
            Map<String, Object> beans) {
        var providers = new StaticListableBeanFactory(beans);
        return new InternalConsoleRuntimeHealthController(availability, providers.getBeanProvider(HealthEndpoint.class),
                providers.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                Clock.fixed(OBSERVED_AT, ZoneOffset.UTC));
    }
}
