package com.nexa.api.catalogcommercialpolicy.application.model;

import java.util.UUID;

public final class CatalogProductImages {
    private CatalogProductImages() { }

    /** A legacy path is present only for previously provisioned static assets. */
    public record Image(UUID id, String altText, String legacyPath) { }

    public record ImageBody(String contentType, byte[] bytes) { }
}
