package com.nexa.api.edge.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class ApiRequestRateLimitFilterTests {
	private final AtomicLong nanoTime = new AtomicLong();
	private final ApiRequestRateLimitFilter filter = new ApiRequestRateLimitFilter(JsonMapper.shared(), 2, nanoTime::get);

	@Test
	void capsRequestsAndRefillsTheBudgetOverTime() throws Exception {
		assertThat(send("GET", "/api/v1/catalog").getStatus()).isEqualTo(200);
		assertThat(send("POST", "/api/v1/authentication/sign-in").getStatus()).isEqualTo(200);

		var limited = send("POST", "/api/v1/authentication/sign-in");
		assertThat(limited.getStatus()).isEqualTo(429);
		assertThat(limited.getHeader("Retry-After")).isEqualTo("1");
		assertThat(limited.getContentAsString()).contains("REQUEST_RATE_LIMITED");

		nanoTime.addAndGet(Duration.ofMillis(500).toNanos());
		assertThat(send("GET", "/api/v1/catalog").getStatus()).isEqualTo(200);
		assertThat(send("GET", "/api/v1/catalog").getStatus()).isEqualTo(429);
	}

	@Test
	void exemptsPreflightsAndHealthChecks() throws Exception {
		send("GET", "/api/v1/catalog");
		send("GET", "/api/v1/catalog");

		assertThat(send("OPTIONS", "/api/v1/catalog").getStatus()).isEqualTo(200);
		assertThat(send("GET", "/actuator/health").getStatus()).isEqualTo(200);
		assertThat(send("GET", "/api/v1/catalog").getStatus()).isEqualTo(429);
	}

	private MockHttpServletResponse send(String method, String path) throws Exception {
		var response = new MockHttpServletResponse();
		filter.doFilter(new MockHttpServletRequest(method, path), response, new MockFilterChain());
		return response;
	}
}
