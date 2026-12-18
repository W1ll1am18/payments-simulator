package io.github.w1ll1am18.paymentssimulator.issuer;

import io.github.w1ll1am18.paymentssimulator.ledger.LedgerService;
import io.github.w1ll1am18.paymentssimulator.ledger.SerializableTx;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.SystemAccount;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Cause;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Entry;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Posting;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

@Service
public class IssuerService {

    private final JdbcClient jdbc;
    private final SerializableTx tx;
    private final LedgerService ledgerService;

    // One issuer (NAP) for now. If a second issuing bank is added,
    // work the bank out from the account instead (add LedgerService.bankOf).
    private static final Bank ISSUER_BANK = Bank.NAP;

    public IssuerService(JdbcClient jdbc, SerializableTx tx, LedgerService ledger) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.ledgerService = ledger;
    }

    /** Puts money into a customer's account. Returns the deposit id. */
    public long deposit(long accountId, BigDecimal amount) {
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("deposit amount must be greater than zero");
        }

        if (amount.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("deposit amount can have at most 2 decimal places");
        }

        //Deposit and entry inserts sit in ONE transaction, no partial inserts.
        Long newId = tx.run("deposit", () -> {
            Long depositId = jdbc.sql("""
            INSERT INTO issuer_deposit (ledger_account_id, amount, currency)
            VALUES (?, ?, ?)
            RETURNING id""")
                .params(accountId, amount, "AUD")
                .query(Long.class).single();

            Long cashAccountID = ledgerService.findInternalAccount(ISSUER_BANK, SystemAccount.CASH);

            Entry entry = new Entry(ISSUER_BANK, Cause.deposit(depositId), "AUD",
                    List.of(new Posting(cashAccountID, amount), new Posting(accountId, amount.negate())),
                    "deposit " + depositId);

            ledgerService.post(entry);
            return depositId;
        });

        return newId;
    }
}