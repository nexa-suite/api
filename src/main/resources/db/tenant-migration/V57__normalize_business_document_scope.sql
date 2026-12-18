-- Workspace is a unique scope anchor. The current schema versions documents
-- by subject, type and format. Preserve that contract and the stored number.
ALTER TABLE business_documents.business_document NO FORCE ROW LEVEL SECURITY;
ALTER TABLE business_documents.document_generation_request NO FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.client_account NO FORCE ROW LEVEL SECURITY;
ALTER TABLE business_documents.object_storage_object NO FORCE ROW LEVEL SECURITY;

ALTER TABLE sales.client_account ADD UNIQUE (workspace_id, id);
ALTER TABLE business_documents.object_storage_object ADD UNIQUE (workspace_id, object_key);
ALTER TABLE business_documents.business_document RENAME TO business_document_record;
ALTER TABLE business_documents.document_generation_request DROP CONSTRAINT fk_document_generation_document;
DROP POLICY business_documents_business_document_tenant_workspace_scope ON business_documents.business_document_record;

ALTER TABLE business_documents.business_document_record DROP COLUMN tenant_id,
    ADD CONSTRAINT fk_business_document_workspace FOREIGN KEY (workspace_id)
        REFERENCES nexa_platform.tenant_workspace_scope_anchor (workspace_id),
    ADD CONSTRAINT fk_business_document_client_workspace FOREIGN KEY (workspace_id, client_account_id)
        REFERENCES sales.client_account (workspace_id, id),
    ADD CONSTRAINT uq_business_document_workspace_id UNIQUE (workspace_id, id),
    ADD CONSTRAINT fk_business_document_object_workspace FOREIGN KEY (workspace_id, storage_object_key)
        REFERENCES business_documents.object_storage_object (workspace_id, object_key),
    ADD CONSTRAINT fk_business_document_replacement_workspace FOREIGN KEY (workspace_id, replacement_of_document_id)
        REFERENCES business_documents.business_document_record (workspace_id, id) ON DELETE RESTRICT;
ALTER TABLE business_documents.document_generation_request
    ADD CONSTRAINT fk_document_generation_document FOREIGN KEY (workspace_id, document_id)
        REFERENCES business_documents.business_document_record (workspace_id, id);
CREATE UNIQUE INDEX uq_business_document_version_v57 ON business_documents.business_document_record
    (workspace_id, subject_type, subject_id, document_type, format, version);
CREATE INDEX ix_business_document_list_v57 ON business_documents.business_document_record
    (workspace_id, document_type, status, created_at DESC, id);
CREATE INDEX ix_business_document_subject_v57 ON business_documents.business_document_record
    (workspace_id, subject_type, subject_id, version DESC, id);
CREATE INDEX ix_business_document_replacement_v57 ON business_documents.business_document_record
    (workspace_id, replacement_of_document_id, version DESC) WHERE replacement_of_document_id IS NOT NULL;

CREATE POLICY business_document_workspace_scope ON business_documents.business_document_record USING (
    workspace_id::text = current_setting('app.current_workspace_id', true) AND EXISTS (
        SELECT 1 FROM nexa_platform.tenant_workspace_scope_anchor a
        WHERE a.workspace_id = business_document_record.workspace_id
          AND a.tenant_id::text = current_setting('app.current_tenant_id', true)
    )
);

-- The scoped public SQL contract reconstructs the Tenant without a second
-- copy. Dedicated workers continue using only their previously granted columns
-- on the stored row, so private checksums and object keys remain restricted.
CREATE VIEW business_documents.business_document WITH (security_invoker=true) AS
SELECT d.id,
       (SELECT a.tenant_id FROM nexa_platform.tenant_workspace_scope_anchor a WHERE a.workspace_id=d.workspace_id) tenant_id,
       d.workspace_id, d.client_account_id, d.subject_type, d.subject_id, d.document_type, d.document_number,
       d.version, d.status, d.format, d.storage_object_key, d.checksum_sha256, d.content_type, d.byte_size,
       d.generated_at, d.generated_by_membership_id, d.failure_code, d.failure_detail, d.created_at, d.updated_at,
       d.replacement_of_document_id
FROM business_documents.business_document_record d;
ALTER VIEW business_documents.business_document ALTER COLUMN version SET DEFAULT 1;
ALTER VIEW business_documents.business_document ALTER COLUMN status SET DEFAULT 'REQUESTED';

CREATE FUNCTION business_documents.insert_scoped_business_document()
RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM nexa_platform.tenant_workspace_scope_anchor a
        WHERE (a.tenant_id,a.workspace_id)=(NEW.tenant_id,NEW.workspace_id)) THEN
        RAISE EXCEPTION USING ERRCODE='23503', MESSAGE='Document scope does not match the Workspace anchor';
    END IF;
    INSERT INTO business_documents.business_document_record
        (id,workspace_id,client_account_id,subject_type,subject_id,document_type,document_number,version,status,format,
         storage_object_key,checksum_sha256,content_type,byte_size,generated_at,generated_by_membership_id,
         failure_code,failure_detail,created_at,updated_at,replacement_of_document_id)
    VALUES (NEW.id,NEW.workspace_id,NEW.client_account_id,NEW.subject_type,NEW.subject_id,NEW.document_type,NEW.document_number,
            NEW.version,NEW.status,NEW.format,NEW.storage_object_key,NEW.checksum_sha256,NEW.content_type,NEW.byte_size,
            NEW.generated_at,NEW.generated_by_membership_id,NEW.failure_code,NEW.failure_detail,NEW.created_at,NEW.updated_at,
            NEW.replacement_of_document_id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER insert_scoped_business_document INSTEAD OF INSERT ON business_documents.business_document
    FOR EACH ROW EXECUTE FUNCTION business_documents.insert_scoped_business_document();
REVOKE ALL ON FUNCTION business_documents.insert_scoped_business_document() FROM PUBLIC;
REVOKE ALL ON business_documents.business_document FROM PUBLIC, nexa_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON business_documents.business_document TO nexa_runtime;
GRANT SELECT, INSERT ON business_documents.business_document TO nexa_business_traceability_worker;

ALTER TABLE business_documents.business_document_record FORCE ROW LEVEL SECURITY;
ALTER TABLE business_documents.document_generation_request FORCE ROW LEVEL SECURITY;
ALTER TABLE sales.client_account FORCE ROW LEVEL SECURITY;
ALTER TABLE business_documents.object_storage_object FORCE ROW LEVEL SECURITY;
