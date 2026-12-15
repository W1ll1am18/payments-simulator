package io.github.w1ll1am18.paymentssimulator.ledger.exceptions;

public class InsufficientFundsException extends RuntimeException {
    public InsufficientFundsException(String message) {
        super(message);
    }
}