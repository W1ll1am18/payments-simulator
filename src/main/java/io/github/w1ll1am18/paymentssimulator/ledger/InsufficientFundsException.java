package io.github.w1ll1am18.paymentssimulator.ledger;

public class InsufficientFundsException extends RuntimeException {
    public InsufficientFundsException(String message) {
        super(message);
    }
}