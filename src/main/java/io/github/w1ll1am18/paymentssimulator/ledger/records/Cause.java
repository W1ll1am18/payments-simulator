package io.github.w1ll1am18.paymentssimulator.ledger.records;

import io.github.w1ll1am18.paymentssimulator.ledger.enums.CauseKind;

//Why an entry exists: the kind of event and its ID in its own table.
public record Cause(CauseKind kind, long id) {

    public static Cause deposit(long depositId)        { return new Cause(CauseKind.DEPOSIT, depositId); }
    public static Cause capture(long authorisationId)  { return new Cause(CauseKind.CAPTURE, authorisationId); }
    public static Cause refund(long refundId)          { return new Cause(CauseKind.REFUND, refundId); }
    public static Cause settlement(long batchId)       { return new Cause(CauseKind.SETTLEMENT, batchId); }
    public static Cause reversal(long reversedEntryId) { return new Cause(CauseKind.REVERSAL, reversedEntryId); }
}