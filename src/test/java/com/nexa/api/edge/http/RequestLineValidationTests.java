package com.nexa.api.edge.http;

import com.nexa.api.fulfillmentdelivery.presentation.DriverDeliveryController;
import com.nexa.api.fulfillmentdelivery.presentation.FulfillmentController;
import com.nexa.api.salescommitment.presentation.purchaserequestdraft.PurchaseRequestDraftController;
import com.nexa.api.salescommitment.presentation.salesorder.ManualSalesOrderDraftController;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Collections;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class RequestLineValidationTests {
    @ParameterizedTest
    @MethodSource("requestsWithMissingLine")
    void rejectsNullItemsInRequestLines(Object request) {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            assertThat(factory.getValidator().validate(request)).singleElement().satisfies(violation ->
                    assertThat(violation.getPropertyPath().toString()).isEqualTo("lines[0].<list element>"));
        }
    }

    @Test
    void allowsOmittingOptionalAttemptLines() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertThat(validator.validate(new DriverDeliveryController.AttemptOutcomeRequest("FAILED", null, null, null, null))).isEmpty();
            assertThat(validator.validate(new FulfillmentController.AttemptRequest("FAILED", null, null, null, null))).isEmpty();
        }
    }

    private static Stream<Object> requestsWithMissingLine() {
        return Stream.of(
                new PurchaseRequestDraftController.LinesRequest(Collections.singletonList(null)),
                new ManualSalesOrderDraftController.ItemsRequest(Collections.singletonList(null)),
                new DriverDeliveryController.AttemptOutcomeRequest("FAILED", null, null, null, Collections.singletonList(null)),
                new FulfillmentController.PickingRequest(null, null, null, null, null, Collections.singletonList(null)),
                new FulfillmentController.ShortageResolutionRequest("Partial stock", Collections.singletonList(null)),
                new FulfillmentController.AttemptRequest("FAILED", null, null, null, Collections.singletonList(null)));
    }
}
