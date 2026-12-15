package io.github.w1ll1am18.paymentssimulator.ledger;

import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Cause;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Entry;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Posting;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

class EntryTest {

    @Test
    void postingRejectsMoreThanTwoDecimalPlaces() {
        assertThatThrownBy(() -> new Posting(1, new BigDecimal("10.499")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("more than 2 decimal places");
    }

    @Test
    void entryNeedsAtLeastTwoPostings() {
        List<Posting> postings = List.of(new Posting(1, new BigDecimal("10.49")));

        assertThatThrownBy(() -> new Entry(Bank.NAP, Cause.capture(7), "AUD", postings, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least 2 postings");
    }

    @Test
    void entryMustBalance() {
        List<Posting> postings = List.of(
                new Posting(1, new BigDecimal("10.49")),
                new Posting(2, new BigDecimal("-10.50")));

        assertThatThrownBy(() -> new Entry(Bank.NAP, Cause.capture(7), "AUD", postings, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not balance");
    }

    @Test
    void balancedEntryIsAccepted() {
        List<Posting> postings = List.of(
                new Posting(1, new BigDecimal("50")),
                new Posting(2, new BigDecimal("-50")));

        Entry entry = new Entry(Bank.NAP, Cause.capture(7), "AUD", postings, null);

        assertThat(entry.postings()).hasSize(2);
        assertThat(entry.postings().get(0).amount()).isEqualByComparingTo("50.00");   // scale fixed to 2
    }

    // your turn: entryNeedsAtLeastTwoPostings
    // your turn: entryMustBalance
}