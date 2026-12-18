-- The attempt owns the allocation and order snapshot. The expectation owns
-- only the rejected quantity per SKU. Keep receipt scope enforced by both FKs.
CREATE TABLE warehouse.delivery_return_attempt (
    attempt_id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    allocation_id uuid NOT NULL,
    order_number varchar(32) NOT NULL,
    UNIQUE (tenant_id, workspace_id, attempt_id),
    FOREIGN KEY (tenant_id, workspace_id, allocation_id)
        REFERENCES warehouse.physical_allocation (tenant_id, workspace_id, id)
);
CREATE INDEX ix_delivery_return_attempt_allocation
    ON warehouse.delivery_return_attempt (tenant_id, workspace_id, allocation_id);

-- These ALTERs lock the relations until Flyway commits the migration. Let the
-- table owner read historical rows within that transaction, including under
-- the provisioner's non-BYPASSRLS migration credentials.
ALTER TABLE warehouse.delivery_return_expectation NO FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.delivery_return_receipt NO FORCE ROW LEVEL SECURITY;

INSERT INTO warehouse.delivery_return_attempt (attempt_id, tenant_id, workspace_id, allocation_id, order_number)
SELECT DISTINCT attempt_id, tenant_id, workspace_id, allocation_id, order_number
FROM warehouse.delivery_return_expectation;

DO $$
DECLARE old_fk name;
BEGIN
    SELECT conname INTO STRICT old_fk
    FROM pg_constraint
    WHERE conrelid = 'warehouse.delivery_return_receipt'::regclass
      AND confrelid = 'warehouse.delivery_return_expectation'::regclass
      AND contype = 'f';
    EXECUTE format('ALTER TABLE warehouse.delivery_return_receipt DROP CONSTRAINT %I', old_fk);
END $$;

ALTER TABLE warehouse.delivery_return_receipt
    ADD CONSTRAINT delivery_return_receipt_attempt_scope_fk
    FOREIGN KEY (tenant_id, workspace_id, attempt_id)
        REFERENCES warehouse.delivery_return_attempt (tenant_id, workspace_id, attempt_id);

DROP POLICY tenant_workspace_isolation ON warehouse.delivery_return_expectation;
ALTER TABLE warehouse.delivery_return_expectation
    DROP CONSTRAINT delivery_return_expectation_pkey,
    DROP COLUMN tenant_id,
    DROP COLUMN workspace_id,
    DROP COLUMN allocation_id,
    DROP COLUMN order_number,
    ADD PRIMARY KEY (attempt_id, sku_id),
    ADD CONSTRAINT delivery_return_expectation_attempt_fk
        FOREIGN KEY (attempt_id) REFERENCES warehouse.delivery_return_attempt (attempt_id);

ALTER TABLE warehouse.delivery_return_receipt
    ADD CONSTRAINT delivery_return_receipt_expected_sku_fk
    FOREIGN KEY (attempt_id, sku_id) REFERENCES warehouse.delivery_return_expectation (attempt_id, sku_id);

ALTER TABLE warehouse.delivery_return_attempt ENABLE ROW LEVEL SECURITY;
ALTER TABLE warehouse.delivery_return_attempt FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_workspace_isolation ON warehouse.delivery_return_attempt USING (
    tenant_id::text = current_setting('app.current_tenant_id', true)
    AND workspace_id::text = current_setting('app.current_workspace_id', true)
);

-- The same expression checks reads and inserts. Include scope explicitly so
-- the policy also fails closed for callers that bypass the parent's RLS.
CREATE POLICY delivery_return_expectation_attempt_scope ON warehouse.delivery_return_expectation USING (
    EXISTS (
        SELECT 1 FROM warehouse.delivery_return_attempt attempt
        WHERE attempt.attempt_id = delivery_return_expectation.attempt_id
          AND attempt.tenant_id::text = current_setting('app.current_tenant_id', true)
          AND attempt.workspace_id::text = current_setting('app.current_workspace_id', true)
    )
);
ALTER TABLE warehouse.delivery_return_expectation FORCE ROW LEVEL SECURITY;
ALTER TABLE warehouse.delivery_return_receipt FORCE ROW LEVEL SECURITY;
REVOKE ALL ON warehouse.delivery_return_attempt FROM PUBLIC, nexa_runtime;
GRANT SELECT, INSERT ON warehouse.delivery_return_attempt TO nexa_runtime;
