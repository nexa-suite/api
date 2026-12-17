package com.nexa.api.catalogcommercialpolicy.application.port.out;

import com.nexa.api.catalogcommercialpolicy.application.model.CatalogScope;
import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.Image;
import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.ImageBody;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CatalogProductImagesPort {
    boolean findFamily(CatalogScope scope, UUID familyId);

    boolean lockFamily(CatalogScope scope, UUID familyId, boolean includeArchived);

    boolean isBuyerSkuVisible(CatalogScope scope, UUID familyId, UUID skuId);

    List<Image> legacy(CatalogScope scope, UUID familyId, UUID skuId);

    List<Image> listUploads(CatalogScope scope, UUID familyId);

    int countUploads(CatalogScope scope, UUID familyId);

    Optional<ImageBody> findContent(CatalogScope scope, UUID familyId, UUID imageId);

    Optional<ImageCommand> findCommand(CatalogScope scope, UUID familyId, String commandDigest);

    Image add(CatalogScope scope, UUID familyId, UUID id, String altText, String commandDigest, String requestDigest,
            ImageBody body);

    boolean remove(CatalogScope scope, UUID familyId, UUID imageId);

    record ImageCommand(Image image, String requestDigest, boolean removed) { }
}
