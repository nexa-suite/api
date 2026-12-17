ALTER TABLE tenant_management.notification_preference
    DROP CONSTRAINT ck_notification_preference_category,
    ADD CONSTRAINT ck_notification_preference_category CHECK (
        event_category IN ('TEMPERATURE_ALERT', 'DOCUMENT_REMINDER', 'ORDER_STATUS', 'INVITATION', 'BUYER_SALES_MESSAGE')
    ),
    ADD CONSTRAINT ck_buyer_sales_message_notification_channel CHECK (
        event_category <> 'BUYER_SALES_MESSAGE' OR channel = 'IN_APP'
    );
