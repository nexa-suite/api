package com.nexa.api.tenantaccessgovernance.iam.infrastructure;

import com.nexa.api.support.PostgresIntegrationSupport;
import com.nexa.api.tenantaccessgovernance.iam.application.model.LoginIdentifier;
import com.nexa.api.tenantaccessgovernance.iam.infrastructure.security.JdbcAuthenticationThrottleAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.http.MediaType;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
class AuthenticationThrottleConcurrencyIT extends PostgresIntegrationSupport {
    @Test void concurrentFailuresUpdateSharedThrottleBuckets() throws Exception {
        try (var executor = Executors.newFixedThreadPool(8)) {
            var tasks = java.util.stream.IntStream.range(0, 8).mapToObj(index -> executor.submit(() -> {
                try {
                    return mockMvc.perform(withBrowserCsrf(post("/api/v1/authentication/sign-in")
                                    .header("Origin", ALLOWED_ORIGIN)
                                    .header("User-Agent", "throttle-it")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"identifier\":\"throttle@icisa-test.local\",\"password\":\"wrong\",\"workspaceSlug\":\"icisa-test\",\"surface\":\"PLATFORM\"}")))
                            .andReturn().getResponse().getStatus();
                } catch (Exception exception) { throw new AssertionError(exception); }
            })).toList();
            for (var task : tasks) assertThat(task.get()).isIn(401, 429);
        }
        assertThat(jdbc.queryForObject("select count(*) from iam.authentication_failure where normalized_identifier=?",
                Integer.class, "throttle@icisa-test.local")).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                select count(distinct failure_count) from iam.authentication_failure
                where normalized_identifier=? or client_fingerprint='source-v2'
                """, Integer.class, "throttle@icisa-test.local")).isEqualTo(1);
    }

    @Test void identifierAndSourceLimitsApplyAcrossPairsAndExpire() {
        var throttle = new JdbcAuthenticationThrottleAdapter(jdbc, 2, 3, 4, Duration.ofMinutes(10), 100);
        Instant now = Instant.now();
        var account = new LoginIdentifier("scoped-login@icisa-test.local");
        var another = new LoginIdentifier("other-login@icisa-test.local");
        assertThat(throttle.recordFailureAndCheck(account, "one", now)).isFalse();
        assertThat(throttle.recordFailureAndCheck(account, "two", now)).isFalse();
        throttle.clear(account, "two");
        assertThat(throttle.recordFailureAndCheck(account, "three", now)).isTrue();
        assertThat(throttle.isThrottled(account, "four", now)).isTrue();
        assertThat(throttle.isThrottled(another, "four", now)).isFalse();
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThat(throttle.recordFailureAndCheck(new LoginIdentifier("login-" + attempt), "four", now)).isFalse();
        }
        assertThat(throttle.recordFailureAndCheck(another, "four", now)).isTrue();
        assertThat(throttle.isThrottled(new LoginIdentifier("unused-login"), "four", now)).isTrue();
        assertThat(throttle.isThrottled(account, "four", now.plus(Duration.ofMinutes(10)))).isFalse();
    }

    @Test void browserAndNativeUseTheSameAttemptLimit() throws Exception {
        String identifier = "transport-limit-" + uuid() + "@example.test";
        String credentials = """
                "identifier":"%s","password":"test-invalid","surface":"PLATFORM"
                """.formatted(identifier).strip();
        for (int attempt = 0; attempt < 4; attempt++) {
            mockMvc.perform(withBrowserCsrf(post("/api/v1/authentication/sign-in")
                            .header("Origin", ALLOWED_ORIGIN).header("User-Agent", "Browser " + attempt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{" + credentials + ",\"workspaceSlug\":\"icisa-test\"}")))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));
        }
        mockMvc.perform(post("/api/v1/authentication/identity-sign-in")
                        .header("X-Nexa-Client", "NATIVE").header("User-Agent", "Mobile")
                        .contentType(MediaType.APPLICATION_JSON).content("{" + credentials + "}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_THROTTLED"));
        assertThat(jdbc.queryForList("""
                select failure_count from iam.authentication_failure where normalized_identifier=?
                """, Integer.class, identifier)).containsExactlyInAnyOrder(5, 5);
    }
}
