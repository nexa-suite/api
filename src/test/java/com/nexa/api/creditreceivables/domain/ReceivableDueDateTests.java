package com.nexa.api.creditreceivables.domain;

import com.nexa.api.creditreceivables.domain.model.receivable.ReceivableDueDate;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ReceivableDueDateTests {
    @Test
    void countsTheAgreedDaysFromThePostingDateInLima() {
        Instant postedBeforeMidnight = Instant.parse("2026-06-01T04:59:59Z");
        assertThat(ReceivableDueDate.forCreditTerm(postedBeforeMidnight, 15))
                .isEqualTo(Instant.parse("2026-06-16T04:59:59.999Z"));
        assertThat(ReceivableDueDate.forCreditTerm(postedBeforeMidnight, 30))
                .isEqualTo(Instant.parse("2026-07-01T04:59:59.999Z"));
        assertThat(ReceivableDueDate.forCreditTerm(Instant.parse("2026-06-01T05:00:00Z"), 15))
                .isEqualTo(Instant.parse("2026-06-17T04:59:59.999Z"));
    }

    @Test
    void theDueDayRemainsPayableUntilTheNextCommercialDay() {
        Instant posted = Instant.parse("2026-06-01T05:00:00Z");
        Instant due = ReceivableDueDate.forCreditTerm(posted, 0);
        assertThat(ReceivableDueDate.startOfCommercialDay(due)).isBefore(due);
        assertThat(ReceivableDueDate.startOfCommercialDay(due.plusMillis(1))).isAfter(due);
        assertThatIllegalArgumentException().isThrownBy(() -> ReceivableDueDate.forCreditTerm(posted, 3651));
    }
}
