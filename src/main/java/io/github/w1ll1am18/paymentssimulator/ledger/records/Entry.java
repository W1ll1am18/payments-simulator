package io.github.w1ll1am18.paymentssimulator.ledger.records;

import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

//One money event in one bank's books. Cannot be constructed unless it balances.
public record Entry(Bank bank, Cause cause, String currency, List<Posting> postings, String description) {

    public Entry {
        Objects.requireNonNull(bank, "bank");
        Objects.requireNonNull(cause, "cause");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(postings, "postings");
        postings = List.copyOf(postings);   // cannot be changed after creation

        if (postings.size() < 2) {
            throw new IllegalArgumentException("an entry needs at least 2 postings, got " + postings.size());
        }
        BigDecimal sum = postings.stream()
                .map(Posting::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (sum.signum() != 0) {
            throw new IllegalArgumentException("entry does not balance: postings sum to " + sum);
        }
    }
}