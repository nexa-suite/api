package com.nexa.api.creditreceivables.domain.model.receivable;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/** Credit terms count calendar days in the commercial timezone. */
public final class ReceivableDueDate {
    private static final ZoneId COMMERCIAL_ZONE = ZoneId.of("America/Lima");

    private ReceivableDueDate() { }

    public static Instant forCreditTerm(Instant postedAt, int days) {
        if (days < 0 || days > 3650) {
            throw new IllegalArgumentException("Credit term days are outside the supported range");
        }
        return LocalDate.ofInstant(postedAt, COMMERCIAL_ZONE).plusDays(days + 1L)
                .atStartOfDay(COMMERCIAL_ZONE).toInstant().minus(1, ChronoUnit.MILLIS);
    }

    public static Instant startOfCommercialDay(Instant now) {
        return LocalDate.ofInstant(now, COMMERCIAL_ZONE).atStartOfDay(COMMERCIAL_ZONE).toInstant();
    }
}
