-- Rejected quantities remain in warehouse custody until physically received and inspected.
CREATE TABLE warehouse.delivery_return_expectation (
    tenant_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    attempt_id uuid NOT NULL,
    sku_id uuid NOT NULL,
    allocation_id uuid NOT NULL,
    order_number varchar(32) NOT NULL,
    quantity numeric(19,4) NOT NULL CHECK (quantity > 0),
    PRIMARY KEY (tenant_id, workspace_id, attempt_id, sku_id),
    FOREIGN KEY (tenant_id, workspace_id, allocation_id)
        REFERENCES warehouse.physical_allocation (tenant_id, workspace_id, id)
);

CREATE TABLE warehouse.delivery_return_receipt (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    attempt_id uuid NOT NULL,
    sku_id uuid NOT NULL,
    allocation_line_id uuid NOT NULL,
    quantity numeric(19,4) NOT NULL CHECK (quantity > 0),
    receive_reason varchar(500) NOT NULL CHECK (length(btrim(receive_reason)) > 0),
    received_by uuid NOT NULL,
    received_at timestamptz NOT NULL DEFAULT current_timestamp,
    status varchar(24) NOT NULL DEFAULT 'HOLD'
        CHECK (status IN ('HOLD', 'RELEASED', 'WASTED', 'RETURNED_TO_SUPPLIER')),
    version bigint NOT NULL DEFAULT 0,
    disposition_reason varchar(500),
    disposed_by uuid,
    disposed_at timestamptz,
    FOREIGN KEY (tenant_id, workspace_id, attempt_id, sku_id)
        REFERENCES warehouse.delivery_return_expectation (tenant_id, workspace_id, attempt_id, sku_id),
    FOREIGN KEY (tenant_id, workspace_id, allocation_line_id)
        REFERENCES warehouse.physical_allocation_line (tenant_id, workspace_id, id),
    CHECK ((status = 'HOLD' AND version = 0 AND disposition_reason IS NULL AND disposed_by IS NULL AND disposed_at IS NULL)
        OR (status <> 'HOLD' AND version = 1 AND length(btrim(disposition_reason)) > 0
            AND disposition_reason IS NOT NULL AND disposed_by IS NOT NULL AND disposed_at IS NOT NULL))
);
CREATE INDEX ix_delivery_return_expectation_allocation
    ON warehouse.delivery_return_expectation (tenant_id, workspace_id, allocation_id, sku_id);
CREATE INDEX ix_delivery_return_receipt_attempt
    ON warehouse.delivery_return_receipt (tenant_id, workspace_id, attempt_id, sku_id);
CREATE INDEX ix_delivery_return_receipt_line
    ON warehouse.delivery_return_receipt (tenant_id, workspace_id, allocation_line_id);
CREATE INDEX ix_delivery_return_receipt_queue
    ON warehouse.delivery_return_receipt (tenant_id, workspace_id, status, received_at DESC, id);

-- Project existing final delivery outcomes without treating any as received.
INSERT INTO warehouse.delivery_return_expectation
    (tenant_id, workspace_id, attempt_id, sku_id, allocation_id, order_number, quantity)
SELECT q.tenant_id, q.workspace_id, q.delivery_attempt_id, q.sku_id,
       f.physical_allocation_id, o.number, sum(q.short_quantity)
FROM logistics.delivery_quantity_outcome q
JOIN logistics.delivery d ON (d.tenant_id, d.workspace_id, d.id) = (q.tenant_id, q.workspace_id, q.delivery_id)
JOIN logistics.fulfillment f ON (f.tenant_id, f.workspace_id, f.id) = (d.tenant_id, d.workspace_id, d.fulfillment_id)
JOIN sales.sales_order o ON (o.tenant_id, o.workspace_id, o.id) = (f.tenant_id, f.workspace_id, f.sales_order_id)
WHERE q.final_resolution AND q.short_quantity > 0
GROUP BY q.tenant_id, q.workspace_id, q.delivery_attempt_id, q.sku_id, f.physical_allocation_id, o.number;

DO $$
DECLARE scoped_table regclass;
BEGIN
    FOREACH scoped_table IN ARRAY ARRAY[
        'warehouse.delivery_return_expectation'::regclass,
        'warehouse.delivery_return_receipt'::regclass
    ] LOOP
        EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', scoped_table);
        EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', scoped_table);
        EXECUTE format('CREATE POLICY tenant_workspace_isolation ON %s USING (
            tenant_id::text = current_setting(''app.current_tenant_id'', true)
            AND workspace_id::text = current_setting(''app.current_workspace_id'', true)
        )', scoped_table);
        EXECUTE format('REVOKE ALL ON %s FROM PUBLIC, nexa_runtime', scoped_table);
        EXECUTE format('GRANT SELECT, INSERT ON %s TO nexa_runtime', scoped_table);
    END LOOP;
END $$;
GRANT UPDATE (status, version, disposition_reason, disposed_by, disposed_at)
    ON warehouse.delivery_return_receipt TO nexa_runtime;
