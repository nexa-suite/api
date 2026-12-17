package com.nexa.api.catalogcommercialpolicy.application.port.in;

import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.Image;
import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.ImageBody;
import com.nexa.api.catalogcommercialpolicy.application.model.CatalogScope;

import java.util.List;
import java.util.UUID;

public interface CatalogProductImagesUseCase {
    int MAX_IMAGE_BYTES = 1024 * 1024;

    List<Image> list(CatalogScope scope, UUID familyId, UUID skuId);

    ImageBody read(CatalogScope scope, UUID familyId, UUID skuId, UUID imageId);

    Image add(CatalogScope scope, UUID familyId, String altText, String commandDigest, String requestDigest,
            ImageBody body);

    void remove(CatalogScope scope, UUID familyId, UUID imageId);
}
