package com.nexa.api.edge.problem;

import com.nexa.api.edge.http.CorrelationIdFilter;
import com.nexa.api.salescommitment.application.exception.PurchaseRequestDraftWarehouseSelectionUnavailableException;
import com.nexa.api.tenantaccessgovernance.iam.application.exception.InvalidAccessContextTicketException;
import com.nexa.api.shared.application.error.TechnicalFailureException;
import com.nexa.api.shared.application.error.ApiResourceNotFoundException;
import com.nexa.api.tenantaccessgovernance.support.application.publicapi.SupportConsoleOperationException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.OptimisticLockingFailureException;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandlerTests.TestController.class)
class GlobalExceptionHandlerTests {
	@Autowired
	private MockMvc mockMvc;
	@Autowired
	private WebApplicationContext webApplicationContext;

	@BeforeEach
	void setUpMockMvcWithCorrelationFilter() {
		mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
				.addFilters(new CorrelationIdFilter()).build();
	}

	@Test
	void returnsValidationProblemDetailsWithCorrelationId() throws Exception {
		mockMvc.perform(post("/test").contentType(MediaType.APPLICATION_JSON).content("{}"))
				.andExpect(status().isBadRequest())
				.andExpect(header().exists(CorrelationIdFilter.HEADER_NAME))
				.andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
				.andExpect(jsonPath("$.correlationId").isNotEmpty())
				.andExpect(jsonPath("$.errors[0].field").value("name"))
				.andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("MethodArgumentNotValidException"))));
	}

	@Test
	void handlesMalformedJsonAndUnsupportedMethod() throws Exception {
		mockMvc.perform(post("/test").contentType(MediaType.APPLICATION_JSON).content("{"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		mockMvc.perform(post("/read-only")).andExpect(status().isMethodNotAllowed()).andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void handlesUnexpectedErrorsWithGenericProblem(CapturedOutput output) throws Exception {
		mockMvc.perform(get("/explode").header(CorrelationIdFilter.HEADER_NAME, "unexpected-log-test"))
				.andExpect(status().isInternalServerError())
				.andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
				.andExpect(jsonPath("$.detail").value("Internal server error"))
				.andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("IllegalStateException"))));
		assertThat(output.getAll())
				.contains("Unexpected API exception correlationId=unexpected-log-test type=java.lang.IllegalStateException")
				.doesNotContain("secret internal detail");
	}

	@Test
	void mapsUnavailableSingleWarehouseToConflict() throws Exception {
		mockMvc.perform(get("/warehouse-selection-unavailable"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("WAREHOUSE_SELECTION_UNAVAILABLE"));
	}

	@Test
	void exposesSafeTechnicalFailureContract() throws Exception {
		mockMvc.perform(get("/technical-failure"))
				.andExpect(status().isBadGateway())
				.andExpect(jsonPath("$.code").value("EXTERNAL_TIMEOUT"))
				.andExpect(jsonPath("$.category").value("EXTERNAL"))
				.andExpect(jsonPath("$.retryable").value(true))
				.andExpect(jsonPath("$.detail").value("An external service did not respond in time"));
	}

	@Test
	void normalizesOptimisticLockingAndDatabaseFailures() throws Exception {
		mockMvc.perform(get("/optimistic").header("If-Match", "\"1\""))
				.andExpect(status().isPreconditionFailed())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
				.andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"))
				.andExpect(jsonPath("$.detail").value("Resource changed by another request"));
		mockMvc.perform(get("/serialization"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("CONCURRENCY_CONFLICT"));
		mockMvc.perform(get("/deadlock"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("CONCURRENCY_CONFLICT"));
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void mapsIntegrityViolationsWithoutLoggingDatabaseDetails(CapturedOutput output) throws Exception {
		String correlationId = "integrity-log-test";
		mockMvc.perform(get("/integrity").header(CorrelationIdFilter.HEADER_NAME, correlationId))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("DATA_INTEGRITY_CONFLICT"))
				.andExpect(jsonPath("$.correlationId").value(correlationId))
				.andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("23505"))));

		assertThat(output.getAll())
				.contains("Data integrity constraint rejected request code=DATA_INTEGRITY_CONFLICT correlationId=" + correlationId)
				.doesNotContain("internal database detail", "internal constraint detail", "java.sql.SQLException");
	}

	@Test
	void handlesControllerMethodValidationAsBadRequest() throws Exception {
		mockMvc.perform(get("/validated-query").param("value", "invalid"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
	}

	@Test
	void preservesClientAccountNotFoundCodeForCustomerRelationshipResources() throws Exception {
		mockMvc.perform(get("/missing-client-account"))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("CLIENT_ACCOUNT_NOT_FOUND"));
		mockMvc.perform(get("/missing-client-address"))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("CLIENT_ACCOUNT_NOT_FOUND"));
	}

	@Test
	void mapsInvalidAccessContextTicketToFrozenUnauthorizedContract() throws Exception {
		mockMvc.perform(get("/invalid-context-ticket"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("CONTEXT_TICKET_INVALID"));
	}

	@Test
	void mapsSupportConsoleOutcomesThroughThePublicContextErrorContract() throws Exception {
		mockMvc.perform(get("/support-forbidden"))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("FORBIDDEN"))
				.andExpect(jsonPath("$.detail").value("Support operation is not authorized"));
		mockMvc.perform(get("/support-conflict"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("INVALID_TRANSITION"))
				.andExpect(jsonPath("$.detail").value("Support request cannot be changed in its current state"));
	}

	@RestController
	public static class TestController {
		@GetMapping("/warehouse-selection-unavailable")
		void unavailableWarehouse() {
			throw new PurchaseRequestDraftWarehouseSelectionUnavailableException();
		}

		@PostMapping("/test")
		void validate(@Valid @RequestBody Payload payload) {
		}

		@GetMapping("/read-only")
		void readOnly() {
		}

		@GetMapping("/explode")
		void explode() {
			throw new IllegalStateException("secret internal detail");
		}

		@GetMapping("/technical-failure")
		void technicalFailure() {
			throw new TechnicalFailureException(TechnicalFailureException.Kind.EXTERNAL_TIMEOUT,
					"provider detail must not reach the client", null, "provider-request-id");
		}

		@GetMapping("/optimistic")
		void optimistic() {
			throw new OptimisticLockingFailureException("internal version");
		}

		@GetMapping("/integrity")
		void integrity() {
			throw new DataIntegrityViolationException("internal database detail",
					new SQLException("internal constraint detail", "23505"));
		}

		@GetMapping("/serialization")
		void serialization() {
			throw new DataAccessResourceFailureException("internal serialization detail",
					new SQLException("internal serialization failure", "40001"));
		}

		@GetMapping("/deadlock")
		void deadlock() {
			throw new DataAccessResourceFailureException("internal deadlock detail",
					new SQLException("internal deadlock detected", "40P01"));
		}

		@GetMapping("/validated-query")
		void validatedQuery(@RequestParam @Pattern(regexp = "VALID") String value) {
		}

		@GetMapping("/missing-client-account")
		void missingClientAccount() {
			throw new ApiResourceNotFoundException("client-account");
		}

		@GetMapping("/missing-client-address")
		void missingClientAddress() {
			throw new ApiResourceNotFoundException("client-account-address");
		}

		@GetMapping("/invalid-context-ticket")
		void invalidContextTicket() {
			throw new InvalidAccessContextTicketException();
		}

		@GetMapping("/support-forbidden")
		void supportForbidden() {
			throw SupportConsoleOperationException.forbidden("internal authorization details");
		}

		@GetMapping("/support-conflict")
		void supportConflict() {
			throw SupportConsoleOperationException.conflict("internal conflict details");
		}
	}

	static class Payload {
		@NotBlank
		private String name;

		public String getName() {
			return name;
		}

		public void setName(String name) {
			this.name = name;
		}
	}
}
