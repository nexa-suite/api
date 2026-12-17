package com.nexa.api.payments.presentation;

import com.nexa.api.edge.problem.GlobalExceptionHandler;
import com.nexa.api.payments.application.publicapi.model.PaymentModels;
import com.nexa.api.payments.application.publicapi.webhooks.PaymentWebhookIntake;
import com.nexa.api.payments.application.service.PaymentServiceFacade;
import jakarta.servlet.ServletInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StripeWebhookRequestTests {
    private static final String PATH = "/api/v1/integrations/stripe/webhooks";
    private static final String SIGNATURE = "test-signature";
    private static final int MAX_WEBHOOK_BYTES = 1024 * 1024;

    private final PaymentController rejectingController = controller((body, signature) -> {
        throw new AssertionError("Invalid webhook reached payment intake");
    });

    @Test
    void passesExactUtf8BodyAndSignatureToPaymentIntake() throws Exception {
        String body = "{ \"label\": \"Envío 🚚\" }\r\n";
        PaymentController controller = controller((receivedBody, receivedSignature) -> {
            assertThat(receivedBody).isEqualTo(body);
            assertThat(receivedSignature).isEqualTo(SIGNATURE);
            return new PaymentModels.WebhookReceipt("evt_test", "RECEIVED");
        });

        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", SIGNATURE).content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.eventId").value("evt_test"));
    }

    @Test
    void rejectsOversizedContentLengthBeforeOpeningBody() throws Exception {
        var request = new MockHttpServletRequest() {
            @Override public long getContentLengthLong() { return MAX_WEBHOOK_BYTES + 1; }
            @Override public ServletInputStream getInputStream() {
                throw new AssertionError("Webhook already exceeds the limit declared in Content-Length");
            }
        };

        assertThat(rejectingController.webhook(request, SIGNATURE).getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
    }

    @Test
    void stopsAtByteLimitWithUnknownContentLength() throws Exception {
        var body = new ByteArrayInputStream(new byte[MAX_WEBHOOK_BYTES + 100]);
        var request = new MockHttpServletRequest() {
            @Override public long getContentLengthLong() { return -1; }
            @Override public ServletInputStream getInputStream() { return new DelegatingServletInputStream(body); }
        };

        assertThat(rejectingController.webhook(request, SIGNATURE).getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
        assertThat(body.available()).isEqualTo(99);
    }

    @Test
    void rejectsInvalidUtf8BeforePaymentIntake() throws Exception {
        MockMvcBuilders.standaloneSetup(rejectingController).setControllerAdvice(new GlobalExceptionHandler()).build()
                .perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", SIGNATURE).content(new byte[]{(byte) 0xc3}))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private static PaymentController controller(PaymentWebhookIntake intake) {
        return new PaymentController(new PaymentServiceFacade(null, intake));
    }
}
