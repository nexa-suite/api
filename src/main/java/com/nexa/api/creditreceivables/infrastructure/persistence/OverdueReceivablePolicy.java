package com.nexa.api.creditreceivables.infrastructure.persistence;

import com.nexa.api.creditreceivables.application.exception.CreditReceivableOperationException;
import com.nexa.api.creditreceivables.domain.model.receivable.ReceivableDueDate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

final class OverdueReceivablePolicy {
    private OverdueReceivablePolicy() { }

    // Credit originations call this after taking the credit account lock and resolving replays.
    static void requireCurrent(JdbcTemplate jdbc, UUID tenantId, UUID workspaceId, UUID customerId,
                               String currency, Instant now) {
        if (hasOverdueBalance(jdbc, tenantId, workspaceId, customerId, currency, now)) {
            throw new CreditReceivableOperationException("CREDIT_BLOCKED_BY_OVERDUE_RECEIVABLE");
        }
    }

    static boolean hasOverdueBalance(JdbcTemplate jdbc, UUID tenantId, UUID workspaceId, UUID customerId,
                                     String currency, Instant now) {
        Instant startOfToday = ReceivableDueDate.startOfCommercialDay(now);
        Boolean overdue = jdbc.queryForObject("""
                select exists (
                    select 1 from payments.receivable
                    where tenant_id=? and workspace_id=? and client_account_id=? and currency=?
                      and status in ('OPEN','PARTIALLY_PAID','OVERDUE') and due_at < ?
                      and amount+coalesce(adjustment_total,0)>amount_paid
                )
                """, Boolean.class, tenantId, workspaceId, customerId, currency, Timestamp.from(startOfToday));
        return Boolean.TRUE.equals(overdue);
    }
}
