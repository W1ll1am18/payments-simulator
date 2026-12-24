package io.github.w1ll1am18.paymentssimulator.issuer;

public record HoldResult(long authorisationId, HoldOutcome status) {}
