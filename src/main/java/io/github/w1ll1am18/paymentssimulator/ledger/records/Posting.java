package io.github.w1ll1am18.paymentssimulator.ledger.records;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

//One line of an entry. Positive is a debit, negative is a credit.
public record Posting(long accountId, BigDecimal amount) {

    public Posting {
        Objects.requireNonNull(amount, "amount");
        if (amount.signum() == 0) {
            throw new IllegalArgumentException("posting amount must not be zero");
        }
        try {
            // 50 becomes 50.00 while 10.499 throws, because Postgres silently rounds it
            amount = amount.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("amount has more than 2 decimal places: " + amount);
        }
    }
}