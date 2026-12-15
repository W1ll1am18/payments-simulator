package io.github.w1ll1am18.paymentssimulator.ledger;

import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Cause;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Entry;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Posting;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test setup helpers. Setup is written in plain SQL so it doesn't depend on the code being tested.
 * Every call creates fresh accounts, so runs never interfere with each other.
 */
final class LedgerFixture {

    // Large starting value so these never collide with cause IDs used by other test classes.
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() * 1000);

    private final JdbcClient jdbc;
    private final TransactionTemplate inTransaction;

    LedgerFixture(JdbcClient jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.inTransaction = new TransactionTemplate(txManager);
    }

    long nextCauseId() {
        return IDS.incrementAndGet();
    }

    /** A new cardholder account at NAP. Liability, may not go below zero. */
    long newCustomer(String name) {
        return jdbc.sql("""
                INSERT INTO ledger_account (bank, category, name, account_type, currency)
                VALUES ('NAP', 'CUSTOMER', ?, 'LIABILITY', 'AUD')
                RETURNING id""")
                .param(name)
                .query(Long.class)
                .single();
    }

    /** A new bank owned account at NAP with a unique code. accountType is ASSET or LIABILITY. */
    long newInternal(String accountType) {
        String code = "TEST_" + accountType + "_" + Long.toString(IDS.incrementAndGet(), 36).toUpperCase();
        return jdbc.sql("""
                INSERT INTO ledger_account (bank, category, code, name, account_type, currency, allow_negative)
                VALUES ('NAP', 'INTERNAL', ?, ?, ?, 'AUD', true)
                RETURNING id""")
                .params(code, "Test " + accountType, accountType)
                .query(Long.class)
                .single();
    }

    /** Gives the customer money: customer minus amount (the bank owes them more), cash plus amount. */
    void deposit(long customer, long cash, String amount) {
        BigDecimal a = new BigDecimal(amount);
        inTransaction.executeWithoutResult(status -> {
            long entryId = insertEntry("DEPOSIT", nextCauseId());
            insertPosting(entryId, customer, a.negate());
            insertPosting(entryId, cash, a);
        });
    }

    /**
     * The capture post() would write, in plain SQL with no checks.
     * Runs inside the caller's transaction. Only for showing what goes wrong without protection.
     */
    void insertCaptureRaw(long causeId, long customer, long payable, String amount) {
        BigDecimal a = new BigDecimal(amount);
        long entryId = insertEntry("CAPTURE", causeId);
        insertPosting(entryId, customer, a);
        insertPosting(entryId, payable, a.negate());
    }

    /** Takes amount from the customer towards the network: customer plus amount, payable minus amount. */
    Entry capture(long causeId, long customer, long payable, String amount) {
        BigDecimal a = new BigDecimal(amount);
        return new Entry(Bank.NAP, Cause.capture(causeId), "AUD",
                List.of(new Posting(customer, a), new Posting(payable, a.negate())),
                "test capture " + causeId);
    }

    int entriesFor(long causeId) {
        return jdbc.sql("""
                SELECT count(*) FROM ledger_entry
                WHERE bank = 'NAP' AND cause_kind = 'CAPTURE' AND cause_id = ?""")
                .param(causeId)
                .query(Integer.class)
                .single();
    }

    private long insertEntry(String causeKind, long causeId) {
        return jdbc.sql("""
                INSERT INTO ledger_entry (bank, cause_kind, cause_id, description)
                VALUES ('NAP', ?, ?, 'test')
                RETURNING id""")
                .params(causeKind, causeId)
                .query(Long.class)
                .single();
    }

    private void insertPosting(long entryId, long accountId, BigDecimal amount) {
        jdbc.sql("""
                INSERT INTO ledger_posting (entry_id, account_id, amount, currency)
                VALUES (?, ?, ?, 'AUD')""")
                .params(entryId, accountId, amount)
                .update();
    }
}
