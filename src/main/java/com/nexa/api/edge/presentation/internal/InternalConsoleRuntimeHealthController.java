package com.nexa.api.edge.presentation.internal;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;

/** Technical projection protected by the internal operator security chain. */
@RestController
@Tag(name = "Internal runtime console")
public final class InternalConsoleRuntimeHealthController {
    private final ApplicationAvailability availability;
    private final ObjectProvider<HealthEndpoint> health;
    private final ObjectProvider<MeterRegistry> metrics;
    private final Clock clock;

    public InternalConsoleRuntimeHealthController(ApplicationAvailability availability,
            ObjectProvider<HealthEndpoint> health, ObjectProvider<MeterRegistry> metrics, Clock clock) {
        this.availability = availability;
        this.health = health;
        this.metrics = metrics;
        this.clock = clock;
    }

    @GetMapping("/api/v1/internal/console/runtime-health")
    @Operation(operationId = "getInternalRuntimeHealth",
            summary = "Read operational health for the current API instance",
            description = "Requires an authenticated internal operator. Returns coarse readiness and database statuses with instance-local HTTP counters.")
    public ResponseEntity<RuntimeHealth> read() {
        boolean ready = availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;
        var snapshot = new RuntimeHealth(clock.instant(), ready ? ServiceState.UP : ServiceState.DOWN,
                databaseState(), traffic());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(snapshot);
    }

    private ServiceState databaseState() {
        var endpoint = health.getIfAvailable();
        var database = endpoint == null ? null : endpoint.healthForPath("db");
        if (database == null) return ServiceState.UNKNOWN;
        var status = database.getStatus();
        if (Status.UP.equals(status)) return ServiceState.UP;
        if (Status.DOWN.equals(status) || Status.OUT_OF_SERVICE.equals(status)) return ServiceState.DOWN;
        return ServiceState.UNKNOWN;
    }

    private Traffic traffic() {
        var registry = metrics.getIfAvailable();
        if (registry == null) return null;
        long responses = 0;
        long serverErrors = 0;
        for (Timer timer : registry.find("http.server.requests").timers()) {
            String status = timer.getId().getTag("status");
            if (status == null || status.length() != 3 || status.charAt(0) < '1' || status.charAt(0) > '5') {
                continue;
            }
            long count = timer.count();
            responses += count;
            if (status.charAt(0) == '5') serverErrors += count;
        }
        return responses == 0 ? null : new Traffic(responses, serverErrors);
    }

    public enum ServiceState { UP, DOWN, UNKNOWN }

    public record RuntimeHealth(Instant observedAt, ServiceState api, ServiceState database, Traffic traffic) { }

    public record Traffic(long responses, long serverErrors) { }
}
