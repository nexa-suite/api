package com.nexa.api.catalogcommercialpolicy.presentation.rest;

import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.Image;
import com.nexa.api.catalogcommercialpolicy.application.port.in.CatalogProductImagesUseCase;
import com.nexa.api.catalogcommercialpolicy.tenantdatabase.TenantCatalogCommercialPolicyRequestPort;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.application.model.CurrentAccessContext;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.PermissionKey;
import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.publicapi.Surface;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@RestController
@Profile("!test")
@RequestMapping("/api/v1/catalog/product-families/{familyId}/images")
@Tag(name = "Catalog Product Images")
@SecurityRequirement(name = "bearerAuth")
public final class CatalogProductImagesController {
    private static final String ACCESS = CatalogHttpSupport.ACCESS_CONTEXT;
    private final ObjectProvider<TenantCatalogCommercialPolicyRequestPort> tenantRequests;

    public CatalogProductImagesController(ObjectProvider<TenantCatalogCommercialPolicyRequestPort> tenantRequests) {
        this.tenantRequests = tenantRequests;
    }

    @GetMapping
    @Operation(operationId = "listProductFamilyImages", summary = "List ordered product family images",
            description = "Buyer must select a currently visible SKU of this family with skuId.")
    public ResponseEntity<List<ImageResponse>> list(@RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID familyId, @RequestParam(required = false) UUID skuId) {
        context.requirePermission(PermissionKey.CATALOG_READ);
        var entries = CatalogHttpSupport.tenantRequest(context, tenantRequests,
                request -> request.images().list(request.readScope(), familyId, skuId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                entries.stream().map(image -> response(familyId, skuId, image)).toList());
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(operationId = "uploadProductFamilyImage", summary = "Upload a product family image",
            description = "Accepts JPEG or PNG up to 1 MiB and 2048 pixels per side. Each family allows eight active uploads.")
    @ApiResponse(responseCode = "201", description = "Image registered")
    public ResponseEntity<ImageResponse> upload(@RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID familyId, @RequestHeader("Idempotency-Key") String commandKey,
            @RequestPart("file") MultipartFile file, @RequestParam(required = false) String altText) throws IOException {
        requireManagement(context);
        CatalogHttpSupport.requireIdempotency(commandKey);
        String alt = altText == null ? "" : altText.strip();
        if (alt.length() > 160 || alt.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Catalog image description is invalid");
        }
        byte[] source;
        try (var input = file.getInputStream()) {
            source = input.readNBytes(CatalogProductImagesUseCase.MAX_IMAGE_BYTES + 1);
        }
        var body = CatalogImageSanitizer.sanitize(source);
        var image = CatalogHttpSupport.tenantRequest(context, tenantRequests, request -> request.images().add(
                request.scope(), familyId, alt, digest(commandKey, new byte[0]), digest(alt, source), body));
        var projected = response(familyId, null, image);
        return ResponseEntity.created(URI.create(projected.url())).body(projected);
    }

    @GetMapping(value = "/{imageId}", produces = { MediaType.IMAGE_JPEG_VALUE, MediaType.IMAGE_PNG_VALUE })
    @Operation(operationId = "readProductFamilyImage", summary = "Read an authorized product image")
    @ApiResponse(responseCode = "200", description = "Authorized image content", content = {
            @Content(mediaType = MediaType.IMAGE_PNG_VALUE, schema = @Schema(type = "string", format = "binary")),
            @Content(mediaType = MediaType.IMAGE_JPEG_VALUE, schema = @Schema(type = "string", format = "binary"))
    })
    public ResponseEntity<byte[]> read(@RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID familyId, @PathVariable UUID imageId, @RequestParam(required = false) UUID skuId) {
        context.requirePermission(PermissionKey.CATALOG_READ);
        var content = CatalogHttpSupport.tenantRequest(context, tenantRequests,
                request -> request.images().read(request.readScope(), familyId, skuId, imageId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(content.contentType())).contentLength(content.bytes().length)
                .body(content.bytes());
    }

    @DeleteMapping("/{imageId}")
    @Operation(operationId = "deleteProductFamilyImage", summary = "Remove an uploaded product image")
    @ApiResponse(responseCode = "204", description = "Image removed")
    public ResponseEntity<Void> delete(@RequestAttribute(ACCESS) CurrentAccessContext context,
            @PathVariable UUID familyId, @PathVariable UUID imageId) {
        requireManagement(context);
        CatalogHttpSupport.tenantRequest(context, tenantRequests, request -> {
            request.images().remove(request.scope(), familyId, imageId);
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    private static void requireManagement(CurrentAccessContext context) {
        context.requireSurface(Surface.PLATFORM);
        context.requirePermission(PermissionKey.CATALOG_PRODUCT_MANAGE);
    }

    private static ImageResponse response(UUID familyId, UUID skuId, Image image) {
        if (image.legacyPath() != null) return new ImageResponse(image.id(), image.altText(), image.legacyPath(), false);
        String path = "/api/v1/catalog/product-families/" + familyId + "/images/" + image.id();
        return new ImageResponse(image.id(), image.altText(), skuId == null ? path : path + "?skuId=" + skuId, true);
    }

    private static String digest(String metadata, byte[] bytes) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(metadata.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required", exception);
        }
    }

    public record ImageResponse(UUID id, String altText, String url, boolean requiresAuthorization) { }
}
