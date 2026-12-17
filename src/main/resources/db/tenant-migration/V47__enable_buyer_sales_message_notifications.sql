ALTER TABLE tenant_management.notification_preference
    DROP CONSTRAINT ck_notification_preference_category,
    ADD CONSTRAINT ck_notification_preference_category CHECK (
        event_category IN ('TEMPERATURE_ALERT', 'DOCUMENT_REMINDER', 'ORDER_STATUS', 'INVITATION', 'BUYER_SALES_MESSAGE')
    ),
    ADD CONSTRAINT ck_buyer_sales_message_notification_channel CHECK (
        event_category <> 'BUYER_SALES_MESSAGE' OR channel = 'IN_APP'
    );

-- Recipient eligibility uses current account assignment and active Buyer association.
GRANT SELECT (sales_owner_membership_id) ON sales.client_account TO nexa_business_traceability_worker;
GRANT SELECT (status) ON sales.client_account_membership TO nexa_business_traceability_worker;

-- The inbox insert names this conflict target for durable recipient deduplication.
GRANT SELECT (event_id, recipient_membership_id) ON notifications.inbox_item TO nexa_business_traceability_worker;
