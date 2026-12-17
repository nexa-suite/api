-- Compatibility orders retain their origin and may link a direct commitment.
-- Orders persisted before this migration can still be read without a commitment.
ALTER TABLE sales.sales_order
    DROP CONSTRAINT ck_sales_order_origin,
    ADD CONSTRAINT ck_sales_order_origin CHECK (
        (origin_type = 'PURCHASE_REQUEST' AND source_purchase_request_id IS NOT NULL)
        OR (origin_type = 'DIRECT_ORDER' AND source_purchase_request_id IS NULL AND commercial_commitment_id IS NOT NULL)
        OR (origin_type = 'MANUAL' AND source_purchase_request_id IS NULL)
    );
