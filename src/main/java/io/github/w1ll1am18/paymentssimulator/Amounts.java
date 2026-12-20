package io.github.w1ll1am18.paymentssimulator;

import java.math.BigDecimal;

public final class Amounts {
    private Amounts() {}

    public static void requireValid(BigDecimal amount, String what) {
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException(what + " amount must be greater than zero");
        }
        if (amount.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException(what + " amount can have at most 2 decimal places");
        }
    }
}
