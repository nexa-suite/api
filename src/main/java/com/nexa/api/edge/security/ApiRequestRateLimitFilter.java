package com.nexa.api.edge.security;

import com.nexa.api.edge.problem.ApiErrorCode;
import com.nexa.api.edge.problem.ApiProblemDetailFactory;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.function.LongSupplier;

/** Gives each API instance a bounded request budget before authentication and database work. */
final class ApiRequestRateLimitFilter extends OncePerRequestFilter {
	private static final double NANOS_PER_SECOND = 1_000_000_000;
	private final ObjectMapper mapper;
	private final int requestsPerSecond;
	private final LongSupplier nanoTime;
	private double available;
	private long lastRefill;

	ApiRequestRateLimitFilter(ObjectMapper mapper, int requestsPerSecond, LongSupplier nanoTime) {
		if (requestsPerSecond < 1) throw new IllegalArgumentException("API request rate limit must be positive");
		this.mapper = mapper;
		this.requestsPerSecond = requestsPerSecond;
		this.nanoTime = nanoTime;
		this.available = requestsPerSecond;
		this.lastRefill = nanoTime.getAsLong();
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String path = request.getRequestURI().substring(request.getContextPath().length());
		return !path.startsWith("/api/") || "OPTIONS".equals(request.getMethod());
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (takePermit()) {
			chain.doFilter(request, response);
			return;
		}
		response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
		response.setHeader(HttpHeaders.RETRY_AFTER, "1");
		response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
		response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		mapper.writeValue(response.getWriter(), ApiProblemDetailFactory.create(HttpStatus.TOO_MANY_REQUESTS,
				ApiErrorCode.REQUEST_RATE_LIMITED, "The API request budget is temporarily exhausted", request));
	}

	private synchronized boolean takePermit() {
		long now = nanoTime.getAsLong();
		available = Math.min(requestsPerSecond, available + (now - lastRefill) * (requestsPerSecond / NANOS_PER_SECOND));
		lastRefill = now;
		if (available < 1) return false;
		available--;
		return true;
	}
}
