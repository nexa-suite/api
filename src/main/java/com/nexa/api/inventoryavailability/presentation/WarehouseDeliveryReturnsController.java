package com.nexa.api.inventoryavailability.presentation;

import com.nexa.api.inventoryavailability.application.WarehouseDeliveryReturns;
import com.nexa.api.inventoryavailability.application.WarehouseOperationsService.WarehouseException;
import com.nexa.api.inventoryavailability.application.port.WarehouseOperationsRequestRunner;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.shared.context.RequestMetadata;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/inventory/delivery-returns")
@Profile("!test")
@SecurityRequirement(name = "bearerAuth")
public final class WarehouseDeliveryReturnsController {
    private static final String ACCESS = "com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext";
    private final WarehouseOperationsRequestRunner operations;

    public WarehouseDeliveryReturnsController(WarehouseOperationsRequestRunner operations) {
        this.operations = operations;
    }

    @GetMapping
    @Operation(operationId = "listWarehouseDeliveryReturns")
    public ResponseEntity<WarehouseDeliveryReturns.Queue> list(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size) {
        var queue = operations.execute(context, service -> service.deliveryReturns().list(context, page, size));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(queue);
    }

    @PostMapping
    @Operation(operationId = "receiveWarehouseDeliveryReturn")
    public ResponseEntity<WarehouseDeliveryReturns.Receipt> receive(
            @RequestAttribute(ACCESS) CurrentAccessContext context,
            @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody ReceiveRequest body) {
        var result = operations.execute(context, service -> service.deliveryReturns()
                .receive(context, body.attemptId(), body.allocationLineId(), body.quantity(), body.reason(), key));
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).eTag(etag(result.version())).body(result);
    }

    @PostMapping("/{id}/dispositions")
    @Operation(operationId = "disposeWarehouseDeliveryReturn")
    public ResponseEntity<WarehouseDeliveryReturns.Receipt> dispose(
            @RequestAttribute(ACCESS) CurrentAccessContext context, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String key, @RequestHeader(value = "If-Match", required = false) String version,
            @Valid @RequestBody DispositionRequest body,
            @RequestAttribute(value = RequestMetadata.CORRELATION_ID_ATTRIBUTE, required = false) Object correlation) {
        long expected = parseVersion(version);
        var result = operations.execute(context, service -> service.deliveryReturns()
                .dispose(context, id, expected, body.decision(), body.reason(), key, String.valueOf(correlation)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag(etag(result.version())).body(result);
    }

    private static long parseVersion(String value) {
        if (value != null && value.matches("\"[01]\"")) return value.charAt(1) - '0';
        throw new WarehouseException("PRECONDITION_REQUIRED", false);
    }

    private static String etag(long version) {
        return "\"" + version + "\"";
    }

    public record ReceiveRequest(@NotNull UUID attemptId, @NotNull UUID allocationLineId,
                                 @NotNull @DecimalMin(value = "0", inclusive = false)
                                 @Digits(integer = 14, fraction = 4) BigDecimal quantity,
                                 @NotBlank @Size(max = 500) String reason) {}
    public record DispositionRequest(@NotBlank @Pattern(regexp = "RELEASE|WASTE|RETURN_TO_SUPPLIER") String decision,
                                     @NotBlank @Size(max = 500) String reason) {}
}
