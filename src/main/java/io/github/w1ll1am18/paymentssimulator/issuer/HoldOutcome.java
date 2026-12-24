package io.github.w1ll1am18.paymentssimulator.issuer;

public enum HoldOutcome {
    NOT_FOUND,
    NOT_APPROVED,
    ALREADY_RELEASED,
    ALREADY_CAPTURED,
    HOLD_EXPIRED,
    EXCEEDS_HOLD,
    SUCCESS
}
