package io.github.w1ll1am18.paymentssimulator.ledger;

import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.SystemAccount;
import io.github.w1ll1am18.paymentssimulator.ledger.exceptions.InsufficientFundsException;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Entry;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Posting;
import org.jspecify.annotations.NonNull;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;

@Service
public class LedgerService {

    private final JdbcClient jdbc;
    private final SerializableTx tx;

    public LedgerService(JdbcClient jdbc, SerializableTx tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /**
     * Writes one entry and its postings. Returns the entry ID.
     * If this cause was already posted, returns the existing entry ID and writes nothing.
     *
     * MANDATORY: the caller must already have started a transaction (the SERIALIZABLE
     * retry wrapper), because a retry must cover the whole business operation, not just this.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public long post(Entry entry) {
        tx.requireSerializable(); //Require transaction to be SERIALIZABLE
        // 1. Load every account used by the entry's
        //    Reject if any account doesn't exist, belongs to a different bank than entry.bank(),
        //    or has a different currency than entry.currency().
        Map<Long, AccountInfo> accounts = loadAccounts(entry);

        // 2. Insert the ledger_entry row with ON CONFLICT (bank, cause_kind, cause_id) DO NOTHING RETURNING id.
        //    No row back means this cause was already posted: look up the existing ID and return it now.
        //    (Do this BEFORE the balance check: a retry of something already posted must not fail
        //    just because the balance has since dropped.)
        // Try to insert. If this cause was already posted, Postgres does nothing and returns no row.
        Optional<Long> newId = insertEntry(entry);

        if (newId.isEmpty()) {
            // Already posted: return the existing entry and write nothing else.
            return jdbc.sql("""
            SELECT id FROM ledger_entry
            WHERE bank = ? AND cause_kind = ? AND cause_id = ?""")
                    .params(entry.bank().name(), entry.cause().kind().name(), entry.cause().id())
                    .query(Long.class)
                    .single();
        }
        long entryId = newId.get();

        // 3. For each account with allowNegative == false: work out its balance after this entry
        //    (current stored sum plus this entry's postings for it, sign flipped for CREDIT accounts).
        //    Below zero means throw InsufficientFundsException.
        checkBalance(entry, accounts);

        // 4. Insert the postings.
        insertPostings(entry, entryId);

        // 5. Return the entry ID.
        return entryId;
    }

    private void insertPostings(Entry entry, long entryId) {
        for (Posting posting : entry.postings()) {
            jdbc.sql("""
            INSERT INTO ledger_posting (entry_id, account_id, amount, currency)
            VALUES (?, ?, ?, ?)""")
                    .params(entryId, posting.accountId(), posting.amount(), entry.currency())
                    .update();
        }
    }

    private @NonNull Optional<Long> insertEntry(Entry entry) {
        Optional<Long> newId = jdbc.sql("""
        INSERT INTO ledger_entry (bank, cause_kind, cause_id, description)
        VALUES (?, ?, ?, ?)
        ON CONFLICT ON CONSTRAINT entry_cause_posted_once DO NOTHING
        RETURNING id""")
                .params(entry.bank().name(), entry.cause().kind().name(), entry.cause().id(), entry.description())
                .query(Long.class)
                .optional();
        return newId;
    }

    private void checkBalance(Entry entry, Map<Long, AccountInfo> accounts) {
        for (AccountInfo account : accounts.values()) {
            if (account.allowNegative()) {
                continue; //Negative is fine because there isnt a hard limit at 0
            }

            BigDecimal thisEntry = BigDecimal.ZERO;
            for (Posting posting : entry.postings()) {
                if (posting.accountId() == account.id()) {
                    thisEntry = thisEntry.add(posting.amount());
                }
            }

            BigDecimal storedAfter = storedSum(account.id()).add(thisEntry);
            BigDecimal shownAfter = "CREDIT".equals(account.normalBalance())
                    ? storedAfter.negate()                   // liabilities: flip to the balance a person sees
                    : storedAfter;

            if (shownAfter.signum() < 0) {
                throw new InsufficientFundsException("account " + account.id()
                        + " would go below zero: balance would be " + shownAfter);
            }
        }
    }

    private @NonNull Map<Long, AccountInfo> loadAccounts(Entry entry) {
        Map<Long, AccountInfo> accounts = new HashMap<>();
        for (Posting posting : entry.postings()) {
            AccountInfo account = loadAccount(posting.accountId())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "account " + posting.accountId() + " does not exist"));

            if (account.bank() != entry.bank()) {
                throw new IllegalArgumentException("account " + account.id() + " belongs to " + account.bank()
                        + ", but this entry is in " + entry.bank() + "'s books");
            }
            if (!account.currency().equals(entry.currency())) {
                throw new IllegalArgumentException("account " + account.id() + " is in " + account.currency()
                        + ", but this entry is in " + entry.currency());
            }
            accounts.put(account.id(), account);
        }
        return accounts;
    }

    // The balance as a CUSTOMER would see it: positive means the bank owes them (for a liability).
    public BigDecimal balance(long accountId) {
        return jdbc.sql("""
                SELECT coalesce(sum(p.amount), 0)
                       * CASE WHEN t.normal_balance = 'CREDIT' THEN -1 ELSE 1 END
                FROM ledger_account a
                JOIN account_type t ON t.code = a.account_type
                LEFT JOIN ledger_posting p ON p.account_id = a.id
                WHERE a.id = ?
                GROUP BY t.normal_balance""")
                .param(accountId)
                .query(BigDecimal.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("no such account: " + accountId));
    }

    // Finds a bank's own internal account by its stable code, never by row ID.
    public long findInternalAccount(Bank bank, SystemAccount code) {
        return jdbc.sql("SELECT id FROM ledger_account WHERE bank = ? AND code = ?")
                .params(bank.name(), code.name())
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException(bank + " has no " + code + " account"));
    }

    // ---------- helpers for post() ----------

    // What post() needs to know about one account.
    record AccountInfo(long id, Bank bank, String currency, boolean allowNegative, String normalBalance) {}

    Optional<AccountInfo> loadAccount(long accountId) {
        return jdbc.sql("""
                SELECT a.id, a.bank, a.currency, a.allow_negative, t.normal_balance
                FROM ledger_account a
                JOIN account_type t ON t.code = a.account_type
                WHERE a.id = ?""")
                .param(accountId)
                .query((rs, row) -> new AccountInfo(
                        rs.getLong("id"),
                        Bank.valueOf(rs.getString("bank")),
                        rs.getString("currency"),
                        rs.getBoolean("allow_negative"),
                        rs.getString("normal_balance")))
                .optional();
    }

    BigDecimal storedSum(long accountId) {
        return jdbc.sql("SELECT coalesce(sum(amount), 0) FROM ledger_posting WHERE account_id = ?")
                .param(accountId)
                .query(BigDecimal.class)
                .single();
    }
}