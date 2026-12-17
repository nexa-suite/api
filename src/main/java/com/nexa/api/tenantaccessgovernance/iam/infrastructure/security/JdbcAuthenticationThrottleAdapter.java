package com.nexa.api.tenantaccessgovernance.iam.infrastructure.security;

import com.nexa.api.tenantaccessgovernance.iam.application.model.LoginIdentifier;
import com.nexa.api.tenantaccessgovernance.iam.application.port.out.AuthenticationThrottlePort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

@Repository
@Profile("!test")
public class JdbcAuthenticationThrottleAdapter implements AuthenticationThrottlePort {
    // Source fingerprints from the HTTP boundary are hex strings. The fixed
    // markers occupy separate key spaces in the existing failure ledger.
    private static final String BUCKETS = """
            with buckets(identifier, fingerprint, threshold, lock_order) as (values
                (:identifier, :source, :pairLimit, 1),
                (:identifier, 'identifier-v2', :identifierLimit, 2),
                (:source, 'source-v2', :sourceLimit, 3)
            )
            """;
    private static final String CHECK = BUCKETS + """
            select exists (
                select 1 from buckets b
                join iam.authentication_failure f on f.normalized_identifier=b.identifier
                    and f.client_fingerprint=b.fingerprint
                where f.window_started_at > :cutoff and f.failure_count >= b.threshold
            )
            """;
    private static final String RECORD = BUCKETS + """
            , updated as (
                insert into iam.authentication_failure as f
                    (id, normalized_identifier, client_fingerprint, failure_count, window_started_at, last_failure_at)
                select gen_random_uuid(), identifier, fingerprint, 1,
                    cast(:now as timestamptz), cast(:now as timestamptz)
                from buckets order by lock_order
                on conflict (normalized_identifier, client_fingerprint) do update set
                    failure_count=case when f.window_started_at <= :cutoff then 1
                        else least(f.failure_count + 1, 1000000) end,
                    window_started_at=case when f.window_started_at <= :cutoff then :now
                        else f.window_started_at end,
                    last_failure_at=greatest(f.last_failure_at, :now)
                returning normalized_identifier, client_fingerprint, failure_count, window_started_at
            )
            select exists (
                select 1 from buckets b
                join updated f on f.normalized_identifier=b.identifier and f.client_fingerprint=b.fingerprint
                where f.window_started_at > :cutoff and f.failure_count >= b.threshold
            )
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final int pairLimit;
    private final int identifierLimit;
    private final int sourceLimit;
    private final Duration window;
    private final int cleanupBatchSize;

    public JdbcAuthenticationThrottleAdapter(JdbcTemplate jdbc,
            @Value("${nexa.security.throttle.max-failures:5}") int pairLimit,
            @Value("${nexa.security.throttle.max-identifier-failures:15}") int identifierLimit,
            @Value("${nexa.security.throttle.max-source-failures:100}") int sourceLimit,
            @Value("${nexa.security.throttle.window:PT15M}") Duration window,
            @Value("${nexa.security.throttle.cleanup-batch-size:100}") int cleanupBatchSize) {
        if (pairLimit < 1 || identifierLimit < pairLimit || sourceLimit < pairLimit
                || Math.max(identifierLimit, sourceLimit) > 1000000 || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("Invalid login throttle limits");
        }
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
        this.pairLimit = pairLimit;
        this.identifierLimit = identifierLimit;
        this.sourceLimit = sourceLimit;
        this.window = window;
        this.cleanupBatchSize = Math.max(1, Math.min(cleanupBatchSize, 1000));
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isThrottled(LoginIdentifier identifier, String source, Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject(CHECK, parameters(identifier, source, now), Boolean.class));
    }

    @Override
    @Transactional
    public void recordFailure(LoginIdentifier identifier, String source, Instant now) {
        recordFailureAndCheck(identifier, source, now);
    }

    @Override
    @Transactional
    public boolean recordFailureAndCheck(LoginIdentifier identifier, String source, Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject(RECORD, parameters(identifier, source, now), Boolean.class));
    }

    @Override
    @Transactional
    public void clear(LoginIdentifier identifier, String source) {
        // Keep the shared counters across origins and identities until their window expires.
        // A successful login clears only that identifier/source pair.
        jdbc.update("""
                delete from iam.authentication_failure
                where normalized_identifier=:identifier and client_fingerprint=:source
                """, new MapSqlParameterSource("identifier", identifier.value()).addValue("source", source));
    }

    @Scheduled(fixedDelayString = "${nexa.security.throttle.cleanup-delay-ms:3600000}",
            initialDelayString = "${nexa.security.throttle.cleanup-initial-delay-ms:3600000}")
    void cleanupExpiredFailures() {
        jdbc.update("""
                delete from iam.authentication_failure
                where last_failure_at < :cutoff and id in (
                    select id from iam.authentication_failure where last_failure_at < :cutoff
                    order by last_failure_at, id limit :batchSize for update skip locked
                )
                """, new MapSqlParameterSource("cutoff", Timestamp.from(Instant.now().minus(window.multipliedBy(2))))
                .addValue("batchSize", cleanupBatchSize));
    }

    private MapSqlParameterSource parameters(LoginIdentifier identifier, String source, Instant now) {
        return new MapSqlParameterSource("identifier", identifier.value()).addValue("source", source)
                .addValue("pairLimit", pairLimit).addValue("identifierLimit", identifierLimit).addValue("sourceLimit", sourceLimit)
                .addValue("now", Timestamp.from(now)).addValue("cutoff", Timestamp.from(now.minus(window)));
    }
}
