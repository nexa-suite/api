package com.nexa.api.catalogcommercialpolicy.application.service;

import com.nexa.api.catalogcommercialpolicy.application.CatalogPermissions;
import com.nexa.api.catalogcommercialpolicy.application.exception.CatalogConflictException;
import com.nexa.api.catalogcommercialpolicy.application.exception.CatalogResourceNotFoundException;
import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.Image;
import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.ImageBody;
import com.nexa.api.catalogcommercialpolicy.application.model.CatalogScope;
import com.nexa.api.catalogcommercialpolicy.application.port.in.CatalogProductImagesUseCase;
import com.nexa.api.catalogcommercialpolicy.application.port.out.CatalogAuthorizationPort;
import com.nexa.api.catalogcommercialpolicy.application.port.out.CatalogProductImagesPort;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Gallery operations within the request's verified tenant transaction. */
public final class CatalogProductImageService implements CatalogProductImagesUseCase {
    private static final int MAX_UPLOADS = 8;
    private final CatalogProductImagesPort port;
    private final CatalogAuthorizationPort authorization;

    public CatalogProductImageService(CatalogProductImagesPort port, CatalogAuthorizationPort authorization) {
        this.port = port;
        this.authorization = authorization;
    }

    @Override
    public List<Image> list(CatalogScope scope, UUID familyId, UUID skuId) {
        requireReadableFamily(scope, familyId, skuId);
        List<Image> images = new ArrayList<>(port.legacy(scope, familyId, skuId));
        images.addAll(port.listUploads(scope, familyId));
        return List.copyOf(images);
    }

    @Override
    public ImageBody read(CatalogScope scope, UUID familyId, UUID skuId, UUID imageId) {
        requireReadableFamily(scope, familyId, skuId);
        return port.findContent(scope, familyId, imageId)
                .orElseThrow(() -> new CatalogResourceNotFoundException("product-image"));
    }

    @Override
    public Image add(CatalogScope scope, UUID familyId, String altText, String commandDigest, String requestDigest,
            ImageBody body) {
        authorization.require(CatalogPermissions.PRODUCT_MANAGE);
        if (scope.buyerView()) throw new CatalogResourceNotFoundException("product-family");
        if (!port.lockFamily(scope, familyId, false)) throw new CatalogResourceNotFoundException("product-family");
        var prior = port.findCommand(scope, familyId, commandDigest);
        if (prior.isPresent()) {
            var saved = prior.get();
            if (saved.removed() || !saved.requestDigest().equals(requestDigest)) {
                throw new CatalogConflictException("CATALOG_IMAGE_COMMAND_CONFLICT");
            }
            return saved.image();
        }
        if (port.countUploads(scope, familyId) >= MAX_UPLOADS) {
            throw new CatalogConflictException("CATALOG_IMAGE_LIMIT");
        }
        return port.add(scope, familyId, UUID.randomUUID(), altText, commandDigest, requestDigest, body);
    }

    @Override
    public void remove(CatalogScope scope, UUID familyId, UUID imageId) {
        authorization.require(CatalogPermissions.PRODUCT_MANAGE);
        if (scope.buyerView()) throw new CatalogResourceNotFoundException("product-family");
        if (!port.lockFamily(scope, familyId, true)) throw new CatalogResourceNotFoundException("product-family");
        if (!port.remove(scope, familyId, imageId)) throw new CatalogResourceNotFoundException("product-image");
    }

    private void requireReadableFamily(CatalogScope scope, UUID familyId, UUID skuId) {
        authorization.require(CatalogPermissions.READ);
        boolean visible = scope.buyerView()
                ? skuId != null && scope.clientAccountId() != null && port.isBuyerSkuVisible(scope, familyId, skuId)
                : port.findFamily(scope, familyId);
        if (!visible) throw new CatalogResourceNotFoundException("product-family");
    }
}
