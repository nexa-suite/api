ALTER TABLE logistics.delivery
    ADD COLUMN continuation_id uuid,
    ADD CONSTRAINT fk_delivery_continuation_scope
        FOREIGN KEY (tenant_id, workspace_id, continuation_id)
        REFERENCES logistics.continuation_delivery (tenant_id, workspace_id, id),
    ADD CONSTRAINT uq_delivery_continuation_scope UNIQUE (tenant_id, workspace_id, continuation_id),
    ADD CONSTRAINT ck_delivery_continuation_fulfillment
        CHECK (continuation_id IS NULL OR (fulfillment_id IS NOT NULL AND dispatch_order_id IS NULL));

CREATE UNIQUE INDEX uq_root_delivery_fulfillment
    ON logistics.delivery (tenant_id, workspace_id, fulfillment_id)
    WHERE continuation_id IS NULL;

CREATE INDEX ix_delivery_fulfillment_scope
    ON logistics.delivery (tenant_id, workspace_id, fulfillment_id)
    WHERE fulfillment_id IS NOT NULL;

ALTER TABLE logistics.delivery DROP CONSTRAINT uq_delivery_fulfillment;
