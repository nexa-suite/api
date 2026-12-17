package com.nexa.api.tenantaccessgovernance.tenantmanagement.presentation.rest;

import com.nexa.api.shared.context.RequestMetadata;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionUseCase;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.port.in.SalesSupervisionUseCase.Assignment;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@Profile("!test")
@RequestMapping("/api/v1/workspace-sales-supervision")
@Tag(name = "Workspace Sales Supervision")
@SecurityRequirement(name = "bearerAuth")
public class SalesSupervisionController {
    private static final String ACCESS_CONTEXT = "com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext";
    private final SalesSupervisionUseCase supervision;

    public SalesSupervisionController(SalesSupervisionUseCase supervision) {
        this.supervision = supervision;
    }

    @GetMapping
    @Operation(operationId = "listWorkspaceSalesSupervision", summary = "List current workspace Sales supervision",
            description = "Company Owner sees every saved assignment in the current workspace. A Business Operations Manager sees only their own effective assignments.")
    @ApiResponse(responseCode = "200", description = "Sales supervision returned")
    @ApiResponse(responseCode = "403", description = "Verified Platform Company Owner or BOM role required")
    public List<Assignment> list(@RequestAttribute(ACCESS_CONTEXT) CurrentAccessContext context) {
        return supervision.list(context);
    }

    @PutMapping("/{salesMembershipId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(operationId = "assignWorkspaceSalesSupervision", summary = "Assign or reassign Sales supervision as Company Owner",
            description = "Requires active internal Sales and BOM memberships in the current workspace. Repeating the same effective assignment has no additional effect.")
    @ApiResponse(responseCode = "204", description = "Sales supervision saved")
    @ApiResponse(responseCode = "403", description = "Verified Platform Company Owner role required")
    @ApiResponse(responseCode = "404", description = "Active same-scope Sales or BOM membership not found")
    public void assign(@RequestAttribute(ACCESS_CONTEXT) CurrentAccessContext context,
            @PathVariable UUID salesMembershipId, @Valid @RequestBody SalesSupervisionAssignmentRequest body, HttpServletRequest request) {
        supervision.assign(context, salesMembershipId, body.bomMembershipId(),
                metadata(request, RequestMetadata.CORRELATION_ID_ATTRIBUTE), metadata(request, RequestMetadata.TRACE_ID_ATTRIBUTE));
    }

    @DeleteMapping("/{salesMembershipId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(operationId = "revokeWorkspaceSalesSupervision", summary = "Revoke Sales supervision as Company Owner",
            description = "Removes the assignment in the current workspace. Repeating the revocation has no additional effect.")
    @ApiResponse(responseCode = "204", description = "Sales supervision removed or absent")
    @ApiResponse(responseCode = "403", description = "Verified Platform Company Owner role required")
    public void revoke(@RequestAttribute(ACCESS_CONTEXT) CurrentAccessContext context,
            @PathVariable UUID salesMembershipId, HttpServletRequest request) {
        supervision.revoke(context, salesMembershipId, metadata(request, RequestMetadata.CORRELATION_ID_ATTRIBUTE),
                metadata(request, RequestMetadata.TRACE_ID_ATTRIBUTE));
    }

    private static String metadata(HttpServletRequest request, String attribute) {
        Object value = request.getAttribute(attribute);
        return value == null ? "unknown" : value.toString();
    }

    public record SalesSupervisionAssignmentRequest(@NotNull UUID bomMembershipId) { }
}
