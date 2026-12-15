package io.github.w1ll1am18.paymentssimulator.ledger.exceptions;

/**
 * Every attempt was cancelled by a clash with another transaction. Nothing was committed.
 * The issuer turns this into a decline with a "system error, try again" reason.
 */
public class RetriesExhaustedException extends RuntimeException {

    private final int attempts;

    public RetriesExhaustedException(String operation, int attempts, Throwable lastClash) {
        super(operation + " gave up after " + attempts
                + " attempts, each cancelled by a clash with another transaction", lastClash);
        this.attempts = attempts;
    }

    public int attempts() {
        return attempts;
    }
}
