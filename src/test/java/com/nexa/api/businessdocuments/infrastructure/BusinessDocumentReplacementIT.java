package com.nexa.api.businessdocuments.infrastructure;

import com.nexa.api.businessdocuments.application.port.ObjectStoragePort;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentOrganizationSnapshotQuery;
import com.nexa.api.businessdocuments.tenantdatabase.TenantBusinessDocumentWorkerRouter;
import com.nexa.api.bootstrap.runtime.boundaries.TenantBusinessDocumentBindingsFactory;
import com.nexa.api.support.NexaWorkflowIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
class BusinessDocumentReplacementIT extends NexaWorkflowIntegrationSupport {
    @Autowired
    private com.nexa.api.businessdocuments.tenantdatabase.TenantDocumentStorageResolver storage;

    @Autowired
    private TenantBusinessDocumentOrganizationSnapshotQuery organizationSnapshots;

    @Autowired
    private TenantBusinessDocumentBindingsFactory documentBindings;

    @Autowired
    private TenantBusinessDocumentWorkerRouter documentWorkerRouter;

    @Test
    void replacementIsLinkedAndIssuedOriginalRemainsDownloadable() throws Exception {
        SalesOrderResource order = createConfirmedSalesOrder();
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        UUID originalId = seedIssuedOrderSummary(order.id());
        String idempotencyKey = "replace-document-" + UUID.randomUUID();

        MvcResult first = mockMvc.perform(post("/api/v1/business-documents/" + originalId + "/replacements")
                        .header("Authorization", "Bearer " + owner)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isAccepted()).andReturn();
        String replacementId = json(first).get("documentId").asText();

        MvcResult retry = mockMvc.perform(post("/api/v1/business-documents/" + originalId + "/replacements")
                        .header("Authorization", "Bearer " + owner)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isAccepted()).andReturn();
        assertThat(json(retry).get("documentId").asText()).isEqualTo(replacementId);

        UUID tenant = UUID.fromString(tenantId());
        UUID workspace = UUID.fromString(workspaceId());
        var organizationSnapshot = organizationSnapshots.find(tenant, workspace)
                .orElseThrow(() -> new IllegalStateException("Verified Tenant organization snapshot is required"));
        // One worker invocation processes one queued request; earlier order documents may precede this replacement.
        for (int attempt = 0; attempt < 20; attempt++) {
            String status = tenantJdbc().queryForObject("select status from business_documents.business_document where tenant_id=? and workspace_id=? and id=?",
                    String.class, tenant, workspace, UUID.fromString(replacementId));
            if ("GENERATED".equals(status) || "FAILED".equals(status)) break;
            var storage = documentBindings.prepareStorage(tenant, workspace);
            documentWorkerRouter.inTransaction(tenant, workspace, tenantJdbc -> {
                documentBindings.bindWorker(tenantJdbc, tenant, workspace, organizationSnapshot, storage)
                        .processPendingGenerationRequests(tenant, workspace);
                return Boolean.TRUE;
            });
        }

        MvcResult replacement = mockMvc.perform(get("/api/v1/business-documents/" + replacementId)
                        .header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk()).andReturn();
        assertThat(json(replacement).get("replacementOfDocumentId").asText()).isEqualTo(originalId.toString());
        assertThat(json(replacement).get("status").asText()).isEqualTo("GENERATED");
        assertThat(tenantJdbc().queryForObject("select status from business_documents.business_document where tenant_id=? and workspace_id=? and id=?",
                String.class, UUID.fromString(tenantId()), UUID.fromString(workspaceId()), originalId)).isEqualTo("GENERATED");
        mockMvc.perform(get("/api/v1/business-documents/" + originalId + "/downloads")
                        .header("Authorization", "Bearer " + owner))
                .andExpect(status().isOk());
    }

    @Test
    void buyerReadPermissionDoesNotAuthorizeReplacingAnIssuedDocument() throws Exception {
        SalesOrderResource order = createConfirmedSalesOrder();
        UUID originalId = seedIssuedOrderSummary(order.id());

        mockMvc.perform(post("/api/v1/business-documents/" + originalId + "/replacements")
                        .header("Authorization", "Bearer " + accessToken(BUYER_EMAIL, "PORTAL"))
                        .header("Idempotency-Key", "buyer-replace-document-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
    }

    @Test
    void evidenceIdempotencyBindsRequestMetadataAndActualUploadedBytes() throws Exception {
        SalesOrderResource order = createConfirmedSalesOrder();
        SalesOrderResource otherOrder = createConfirmedSalesOrder();
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        String idempotencyKey = "driver-evidence-fingerprint-" + UUID.randomUUID();
        byte[] original = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
        byte[] changed = original.clone();
        changed[changed.length - 1] = 5;

        MvcResult first = uploadEvidence(owner, idempotencyKey, order.id(), "proof.png", "image/png", original)
                .andExpect(status().isCreated()).andReturn();
        String evidenceId = json(first).get("id").asText();
        MvcResult identicalReplay = uploadEvidence(owner, idempotencyKey, order.id(), "proof.png", "image/png", original)
                .andExpect(status().isCreated()).andReturn();
        assertThat(json(identicalReplay).get("id").asText()).isEqualTo(evidenceId);

        uploadEvidence(owner, idempotencyKey, order.id(), "proof.png", "image/png", changed)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_PAYLOAD_CONFLICT"));
        uploadEvidence(owner, idempotencyKey, order.id(), "other.png", "image/png", original)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_PAYLOAD_CONFLICT"));
        uploadEvidence(owner, idempotencyKey, order.id(), "proof.png", "image/jpeg", original)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_PAYLOAD_CONFLICT"));
        uploadEvidence(owner, idempotencyKey, otherOrder.id(), "proof.png", "image/png", original)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_PAYLOAD_CONFLICT"));
    }

    @Test
    void historicalResourceMismatchRejectsDownloadsScansAndDeletesWithoutChangingEvidenceState() throws Exception {
        SalesOrderResource order = createConfirmedSalesOrder();
        UUID document = seedIssuedOrderSummary(order.id());
        UUID tenant = UUID.fromString(tenantId());
        UUID workspace = UUID.fromString(workspaceId());
        String owner = accessToken(OWNER_EMAIL, "PLATFORM");
        tenantJdbc().update("update business_documents.object_storage_object set bucket_name='nexa-private' "
                + "where object_key=(select storage_object_key from business_documents.business_document where id=?)", document);
        mockMvc.perform(get("/api/v1/business-documents/" + document + "/downloads").header("Authorization", "Bearer " + owner))
                .andExpect(status().isServiceUnavailable());

        byte[] bytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
        var uploaded = uploadEvidence(owner, "resource-mismatch-" + UUID.randomUUID(), order.id(), "proof.png", "image/png", bytes)
                .andExpect(status().isCreated()).andReturn();
        UUID evidence = UUID.fromString(json(uploaded).get("id").asText());
        tenantJdbc().update("update business_documents.object_storage_object set bucket_name='wrong-resource' "
                + "where object_key=(select object_key from business_documents.evidence_object where id=?)", evidence);
        tenantJdbc().update("update business_documents.evidence_object set created_at=current_timestamp-interval '100 days',lifecycle_status='QUARANTINED',claim_token=null,lease_until=null,next_scan_at=null,scan_attempt_count=0 where id=?", evidence);
        String stateBefore = tenantJdbc().queryForObject("select lifecycle_status from business_documents.evidence_object where id=?", String.class, evidence);
        var scopedStorage = documentBindings.prepareStorage(tenant, workspace);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> documentWorkerRouter.inTransaction(tenant, workspace, jdbc -> {
            documentBindings.bindEvidenceWorker(jdbc, scopedStorage).processPendingEvidenceScans(tenant, workspace);
            return Boolean.TRUE;
        })).isInstanceOf(com.nexa.api.shared.application.error.TechnicalFailureException.class);
        assertThat(tenantJdbc().queryForObject("select lifecycle_status from business_documents.evidence_object where id=?", String.class, evidence))
                .isEqualTo(stateBefore);
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/business-document-evidence/" + evidence)
                        .header("Authorization", "Bearer " + owner))
                .andExpect(status().isServiceUnavailable());
        assertThat(tenantJdbc().queryForObject("select lifecycle_status from business_documents.evidence_object where id=?", String.class, evidence))
                .isEqualTo(stateBefore);
    }

    private org.springframework.test.web.servlet.ResultActions uploadEvidence(String token, String key, String subjectId,
            String filename, String contentType, byte[] bytes) throws Exception {
        return mockMvc.perform(multipart("/api/v1/business-document-evidence")
                .file(new MockMultipartFile("file", filename, contentType, bytes))
                .param("subjectType", "SALES_ORDER")
                .param("subjectId", subjectId)
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key));
    }

    private UUID seedIssuedOrderSummary(String salesOrderId) {
        UUID originalId = UUID.randomUUID();
        UUID tenant = UUID.fromString(tenantId());
        UUID workspace = UUID.fromString(workspaceId());
        UUID clientAccount = UUID.fromString(tenantJdbc().queryForObject(
                "select client_account_id::text from sales.sales_order where tenant_id=? and workspace_id=? and id=?",
                String.class, tenant, workspace, UUID.fromString(salesOrderId)));
        Instant now = Instant.now();
        String objectKey = "documents/" + tenant + "/" + workspace + "/" + UUID.randomUUID() + ".pdf";
        byte[] content = "%PDF-1.7\nNexa issued document".getBytes(StandardCharsets.US_ASCII);
        var tenantStorage = storage.bind(tenant, workspace);
        ObjectStoragePort.StoredObject stored = tenantStorage.put(objectKey, new ByteArrayInputStream(content), content.length, "application/pdf");
        tenantJdbc().update("insert into business_documents.object_storage_object (object_key,tenant_id,workspace_id,bucket_name,checksum_sha256,content_type,byte_size,private_object,created_at) values (?,?,?,?,?,?,?,?,?)",
                stored.objectKey(), tenant, workspace, tenantStorage.resourceName(), stored.checksumSha256(), stored.contentType(), stored.byteSize(), true, Timestamp.from(now));
        tenantJdbc().update("insert into business_documents.business_document (id,tenant_id,workspace_id,client_account_id,subject_type,subject_id,document_type,version,status,format,storage_object_key,checksum_sha256,content_type,byte_size,generated_at,created_at,updated_at) values (?,?,?,?,? ,? ,?,1,'GENERATED','PDF',?,?,?,?,?,?,?)",
                originalId, tenant, workspace, clientAccount, "SALES_ORDER", UUID.fromString(salesOrderId), "ORDER_SUMMARY",
                stored.objectKey(), stored.checksumSha256(), stored.contentType(), stored.byteSize(), Timestamp.from(now), Timestamp.from(now), Timestamp.from(now));
        return originalId;
    }
}
