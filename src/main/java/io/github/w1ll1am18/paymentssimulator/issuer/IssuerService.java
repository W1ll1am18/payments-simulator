package io.github.w1ll1am18.paymentssimulator.issuer;

import io.github.w1ll1am18.paymentssimulator.Amounts;
import io.github.w1ll1am18.paymentssimulator.ledger.LedgerService;
import io.github.w1ll1am18.paymentssimulator.ledger.SerializableTx;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.SystemAccount;
import io.github.w1ll1am18.paymentssimulator.ledger.exceptions.RetriesExhaustedException;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Cause;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Entry;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Posting;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

@Service
public class IssuerService {

    private final JdbcClient jdbc;
    private final SerializableTx tx;
    private final LedgerService ledgerService;
    private static final Logger log = LoggerFactory.getLogger(IssuerService.class);

    // One issuer (NAP) for now. If a second issuing bank is added,
    // work the bank out from the account instead (add LedgerService.bankOf).
    private static final Bank ISSUER_BANK = Bank.NAP;
    private static final int HOLD_WINDOW_DAYS = 7; // hold window; becomes a setting later

    record CardAccount(long cardId, long accountId) {}
    record HoldState(AuthorisationStatus status, boolean pastDeadline) {}

    public IssuerService(JdbcClient jdbc, SerializableTx tx, LedgerService ledger) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.ledgerService = ledger;
    }

    /** Puts money into a customer's account. Returns the deposit id. */
    public long deposit(long accountId, BigDecimal amount) {
        Amounts.requireValid(amount, "deposit");

        //Deposit and entry inserts sit in ONE transaction, no partial inserts.
        return tx.run("deposit", () -> {
            long depositId = jdbc.sql("""
            INSERT INTO issuer_deposit (ledger_account_id, amount, currency)
            VALUES (?, ?, ?)
            RETURNING id""")
                    .params(accountId, amount, "AUD")
                    .query(Long.class).single();

            long cashAccountID = ledgerService.findInternalAccount(ISSUER_BANK, SystemAccount.CASH);

            Entry entry = new Entry(ISSUER_BANK, Cause.deposit(depositId), "AUD",
                    List.of(new Posting(cashAccountID, amount), new Posting(accountId, amount.negate())),
                    "deposit " + depositId);

            ledgerService.post(entry);
            return depositId;
        });
    }

    public AuthorisationResult authorise(String cardNumber, BigDecimal amount, String merchant) {
        Amounts.requireValid(amount, "authorisation");
        try {
            //Get authorisation result from card and issuer
            return tx.run("authorise", () -> {
                tx.requireSerializable();
                //Find card. Check ledgerID and cardID exist first
                Optional<CardAccount> card = jdbc.sql("""
            SELECT id, ledger_account_id FROM issuer_card WHERE card_number = ?""")
                        .param(cardNumber)
                        .query((rs, row) -> new CardAccount(rs.getLong("id"), rs.getLong("ledger_account_id")))
                        .optional();

                if (card.isEmpty()) {
                    return new AuthorisationResult(null, AuthorisationStatus.DECLINED, "CARD_NOT_FOUND");
                }

                //Get posted balance
                CardAccount c = card.get();
                long accountId = c.accountId();
                long cardId = c.cardId();
                BigDecimal postedBalance = ledgerService.balance(accountId);

                //Get holds total
                BigDecimal heldBalance = jdbc.sql("""
                SELECT coalesce(sum(amount), 0) FROM issuer_active_hold WHERE ledger_account_id = ?
            """).params(accountId).query(BigDecimal.class).single();

                String insufficientFunds = "INSUFFICIENT_FUNDS";
                BigDecimal availableBalance = postedBalance.subtract(heldBalance);
                //If amount held is more than available balance
                if (amount.compareTo(availableBalance) > 0) {
                    long authId = jdbc.sql("""
                    INSERT INTO issuer_authorisation (card_id, ledger_account_id, amount, currency, merchant, status, decline_reason)
                    VALUES (?, ?, ?, 'AUD', ?, ?, ?)
                    RETURNING id""")
                            .params(cardId, accountId, amount, merchant, AuthorisationStatus.DECLINED.name(), insufficientFunds)
                            .query(Long.class).single();

                    return new AuthorisationResult(authId, AuthorisationStatus.DECLINED, insufficientFunds);
                }

                long authId = jdbc.sql("""
                INSERT INTO issuer_authorisation (card_id, ledger_account_id, amount, currency, merchant, status, expires_at)
                VALUES (?, ?, ?, 'AUD', ?, ?, now() + make_interval(days => ?))
                RETURNING id""")
                        .params(cardId, accountId, amount, merchant, AuthorisationStatus.APPROVED.name(), HOLD_WINDOW_DAYS)
                        .query(Long.class).single();

                return new AuthorisationResult(authId, AuthorisationStatus.APPROVED, null);
            });
        } catch (RetriesExhaustedException e) {
            log.warn("authorise gave up after repeated clashes", e);
            return new AuthorisationResult(null, AuthorisationStatus.DECLINED, "SYSTEM_ERROR");
        }
    }

    public HoldResult capture(long authorisationId, BigDecimal amount) {
        //Validate amount
        Amounts.requireValid(amount, "capture");

        //In tx.run
        return tx.run("capture", () -> {
            Optional<Long> accountId = captureIfActive(authorisationId, amount);

            if (accountId.isEmpty()) {
                return refusal(authorisationId);
            }

            long payable = ledgerService.findInternalAccount(ISSUER_BANK, SystemAccount.PAYABLE_TO_NETWORK);
            ledgerService.post(entry(Cause.capture(authorisationId), accountId.get(), payable, amount));
            return new HoldResult(authorisationId, HoldOutcome.SUCCESS);
        });
    }

    public HoldResult release(long authorisationId) {
        return tx.run("release", () -> {
            if (!releaseIfActive(authorisationId)) return refusal(authorisationId);
            return new HoldResult(authorisationId, HoldOutcome.SUCCESS);
        });
    }

    private @NonNull Optional<HoldState> getHoldState(long authorisationId) {
        return jdbc.sql("""
            SELECT status, expires_at <= now() AS past_deadline
            FROM issuer_authorisation WHERE id = ?""")
            .param(authorisationId)
            .query((rs, row) -> new HoldState(
            AuthorisationStatus.valueOf(rs.getString("status")),
            rs.getBoolean("past_deadline")))
            .optional();
    }

    private @NonNull Optional<Long> captureIfActive(long authorisationId, BigDecimal amount) {
        return jdbc.sql("""
                UPDATE issuer_active_hold
                SET status = 'CAPTURED', captured_amount = ?
                WHERE id = ? AND amount >= ?
                RETURNING ledger_account_id""")
        .params(amount, authorisationId, amount)
        .query(Long.class)
        .optional();
    }

    private boolean releaseIfActive(long authorisationId) {
        return jdbc.sql("UPDATE issuer_active_hold SET status = 'RELEASED' WHERE id = ?")
                .param(authorisationId)
                .update() == 1;
    }

    private Entry entry(Cause cause, long debitAccount, long creditAccount, BigDecimal amount) {
        return new Entry(Bank.NAP, cause, "AUD",
                List.of(new Posting(debitAccount, amount), new Posting(creditAccount, amount.negate())),
                null);
    }

    private HoldResult refusal(long authorisationId) {
        Optional<HoldState> found = getHoldState(authorisationId);
        if (found.isEmpty()) {
            return new HoldResult(authorisationId, HoldOutcome.NOT_FOUND);
        }

        HoldState hold = found.get();
        HoldOutcome reason = switch (hold.status()) {
            case CAPTURED -> HoldOutcome.ALREADY_CAPTURED;
            case RELEASED -> HoldOutcome.ALREADY_RELEASED;
            case DECLINED -> HoldOutcome.NOT_APPROVED;
            case EXPIRED  -> HoldOutcome.HOLD_EXPIRED;
            case APPROVED -> hold.pastDeadline()
                    ? HoldOutcome.HOLD_EXPIRED
                    : HoldOutcome.EXCEEDS_HOLD;
        };
        return new HoldResult(authorisationId, reason);
    }
}