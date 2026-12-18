package com.nexa.api.catalogcommercialpolicy.infrastructure.persistence;

import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.Image;
import com.nexa.api.catalogcommercialpolicy.application.model.CatalogProductImages.ImageBody;
import com.nexa.api.catalogcommercialpolicy.application.model.CatalogScope;
import com.nexa.api.catalogcommercialpolicy.application.port.out.CatalogProductImagesPort;
import com.nexa.api.catalogcommercialpolicy.infrastructure.query.JdbcCatalogItemQueryAdapter;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class JdbcCatalogProductImagesAdapter implements CatalogProductImagesPort {
    private static final String FAMILY_SCOPE = "tenant_id=? and workspace_id=? and id=?";
    private static final String IMAGE_SCOPE = """
            exists (select 1 from catalog_management.product_family family
                    where family.tenant_id=? and family.workspace_id=? and family.id=product_family_image.family_id)
            and family_id=?
            """;
    private final JdbcTemplate jdbc;

    public JdbcCatalogProductImagesAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean findFamily(CatalogScope scope, UUID familyId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from catalog_management.product_family where " + FAMILY_SCOPE + ")",
                Boolean.class, scope.tenantId(), scope.workspaceId(), familyId));
    }

    @Override
    public boolean lockFamily(CatalogScope scope, UUID familyId, boolean includeArchived) {
        return !jdbc.query("select id from catalog_management.product_family where " + FAMILY_SCOPE
                        + (includeArchived ? "" : " and status<>'ARCHIVED'") + " for update",
                (rs, row) -> rs.getObject(1, UUID.class), scope.tenantId(), scope.workspaceId(), familyId).isEmpty();
    }

    @Override
    public boolean isBuyerSkuVisible(CatalogScope scope, UUID familyId, UUID skuId) {
        return JdbcCatalogItemQueryAdapter.hasVisibleBuyerOffer(jdbc, scope, familyId, skuId);
    }

    @Override
    public List<Image> legacy(CatalogScope scope, UUID familyId, UUID skuId) {
        return jdbc.query("""
                select pa.id, pa.alt_text, pa.asset_path from catalog_management.product_asset_reference pa
                where pa.tenant_id=? and pa.workspace_id=?
                  and pa.asset_path ~ '^/catalog-items/[A-Za-z0-9][A-Za-z0-9._-]*[.](png|jpg|jpeg|webp|avif)$'
                  and exists (
                    select 1 from catalog_management.sellable_sku sku
                    where sku.tenant_id=pa.tenant_id and sku.workspace_id=pa.workspace_id
                      and sku.legacy_product_id=pa.product_id and sku.family_id=?
                      and (cast(? as uuid) is null or sku.id=?)
                  )
                order by pa.sort_order, pa.id limit 16
                """, (rs, row) -> new Image(rs.getObject("id", UUID.class), rs.getString("alt_text"),
                rs.getString("asset_path")), scope.tenantId(), scope.workspaceId(), familyId, skuId, skuId);
    }

    @Override
    public List<Image> listUploads(CatalogScope scope, UUID familyId) {
        return jdbc.query("select id,alt_text from catalog_management.product_family_image where "
                        + IMAGE_SCOPE + " and removed_at is null order by sort_order",
                (rs, row) -> new Image(rs.getObject("id", UUID.class), rs.getString("alt_text"), null),
                scope.tenantId(), scope.workspaceId(), familyId);
    }

    @Override
    public int countUploads(CatalogScope scope, UUID familyId) {
        return jdbc.queryForObject("select count(*) from catalog_management.product_family_image where "
                        + IMAGE_SCOPE + " and removed_at is null",
                Integer.class, scope.tenantId(), scope.workspaceId(), familyId);
    }

    @Override
    public Optional<ImageBody> findContent(CatalogScope scope, UUID familyId, UUID imageId) {
        return jdbc.query("select content_type,image_bytes from catalog_management.product_family_image where "
                        + IMAGE_SCOPE + " and id=? and removed_at is null",
                (rs, row) -> new ImageBody(rs.getString("content_type"), rs.getBytes("image_bytes")),
                scope.tenantId(), scope.workspaceId(), familyId, imageId).stream().findFirst();
    }

    @Override
    public Optional<ImageCommand> findCommand(CatalogScope scope, UUID familyId, String commandDigest) {
        return jdbc.query("select id,alt_text,request_sha256,removed_at from catalog_management.product_family_image where "
                        + IMAGE_SCOPE + " and command_key_sha256=?",
                (rs, row) -> new ImageCommand(new Image(rs.getObject("id", UUID.class), rs.getString("alt_text"), null),
                        rs.getString("request_sha256"), rs.getTimestamp("removed_at") != null),
                scope.tenantId(), scope.workspaceId(), familyId, commandDigest).stream().findFirst();
    }

    @Override
    public Image add(CatalogScope scope, UUID familyId, UUID id, String altText, String commandDigest,
            String requestDigest, ImageBody body) {
        int written = jdbc.update("""
                insert into catalog_management.product_family_image
                  (family_id,id,sort_order,content_type,alt_text,image_bytes,command_key_sha256,request_sha256)
                select family.id,?,(select coalesce(max(image.sort_order),0)+1
                    from catalog_management.product_family_image image where image.family_id=family.id),?,?,?,?,?
                from catalog_management.product_family family
                where family.tenant_id=? and family.workspace_id=? and family.id=?
                """, id, body.contentType(), altText, body.bytes(), commandDigest, requestDigest,
                scope.tenantId(), scope.workspaceId(), familyId);
        if (written != 1) throw new IllegalStateException("Scoped product family was not available for image insertion");
        return new Image(id, altText, null);
    }

    @Override
    public boolean remove(CatalogScope scope, UUID familyId, UUID imageId) {
        return jdbc.update("update catalog_management.product_family_image set image_bytes=null,"
                        + "removed_at=coalesce(removed_at,current_timestamp) where " + IMAGE_SCOPE + " and id=?",
                scope.tenantId(), scope.workspaceId(), familyId, imageId) == 1;
    }
}
