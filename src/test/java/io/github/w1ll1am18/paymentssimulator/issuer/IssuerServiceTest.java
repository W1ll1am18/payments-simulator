package io.github.w1ll1am18.paymentssimulator.issuer;

import io.github.w1ll1am18.paymentssimulator.PostgresTestConfig;
import io.github.w1ll1am18.paymentssimulator.ledger.LedgerService;
import io.github.w1ll1am18.paymentssimulator.ledger.SerializableTx;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.SystemAccount;
import io.github.w1ll1am18.paymentssimulator.ledger.exceptions.RetriesExhaustedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;

@SpringBootTest
@Import(PostgresTestConfig.class)
class IssuerServiceTest {

    @Autowired IssuerService issuerService;
    @Autowired LedgerService ledgerService;
    @Autowired JdbcClient jdbc;
    @Autowired SerializableTx tx;

    long sam, cash;

    @BeforeEach
    void setUp() {
        sam  = account(Bank.NAP, "CUSTOMER", null, "Sam's account", "LIABILITY", false); // fresh every test
        cash = ledgerService.findInternalAccount(Bank.NAP, SystemAccount.CASH);           // seeded by V6
    }

    // ---------- tests ------------

    @Test
    void depositIncreasesBalance () {
        BigDecimal cashBefore = ledgerService.balance(cash);
        long depositId = issuerService.deposit(sam, new BigDecimal("200.00"));
        int entries = countEntries(depositId);

        assertThat(entries).isEqualTo(1);
        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("200");
        assertThat(ledgerService.balance(cash).subtract(cashBefore)).isEqualByComparingTo("200");

    }

    @Test
    void rejectsMoreThanTwoDecimalPlaces() {
        assertThatThrownBy(() -> issuerService.deposit(sam, new BigDecimal("200.001")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deposit amount can have at most 2 decimal places");

        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("0");
    }

    @Test
    void rejectsZeroAndNegative() {
        assertThatThrownBy(() -> issuerService.deposit(sam, new BigDecimal("-0.01")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deposit amount must be greater than zero");

        assertThatThrownBy(() -> issuerService.deposit(sam, new BigDecimal("0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deposit amount must be greater than zero");

        assertThatThrownBy(() -> issuerService.deposit(sam, new BigDecimal("0.000")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deposit amount must be greater than zero");
    }

    // ---------- authorise ----------

    @Test
    void authoriseWithinAvailableIsApprovedAndHeld() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        String card = newCard(sam);

        AuthorisationResult result = issuerService.authorise(card, new BigDecimal("50.00"), "Bean Co");

        assertThat(result.status()).isEqualTo(AuthorisationStatus.APPROVED);
        assertThat(result.id()).isNotNull();
        assertThat(result.declineReason()).isNull();

        // The row is the hold: APPROVED, with a deadline about 7 days away
        Boolean deadlineAboutAWeek = jdbc.sql("""
            SELECT expires_at BETWEEN now() + interval '6 days 23 hours'
                                  AND now() + interval '7 days 1 hour'
            FROM issuer_authorisation WHERE id = ? AND status = 'APPROVED'""")
                .param(result.id())
                .query(Boolean.class)
                .single();
        assertThat(deadlineAboutAWeek).isTrue();

        // Nothing moved in the ledger, but 50 is now held
        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("200");
        assertThat(heldFor(sam)).isEqualByComparingTo("50");
    }

    @Test
    void insufficientFunds() {
        issuerService.deposit(sam, new BigDecimal("100.00"));
        String card = newCard(sam);

        AuthorisationResult result = issuerService.authorise(card, new BigDecimal("150.00"), "Bean Co");
        Map<String, Object> row = jdbc.sql("""
        SELECT status, decline_reason, expires_at FROM issuer_authorisation WHERE id = ?""")
                .param(result.id())
                .query()
                .singleRow();

        assertThat(row.get("status")).isEqualTo("DECLINED");
        assertThat(row.get("decline_reason")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(row.get("expires_at")).isNull();

        assertThat(result.status()).isEqualTo(AuthorisationStatus.DECLINED);
        assertThat(result.id()).isNotNull();
        assertThat(result.declineReason()).isNotNull();

        // No hold was made
        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("100");
        assertThat(heldFor(sam)).isEqualByComparingTo("0");
    }

    @Test
    void releasedAndExpiredDoNotCount() {
        issuerService.deposit(sam, new BigDecimal("300.00"));
        String card = newCard(sam);
        long cardId = cardIdOf(card);

        insertHold(cardId, sam, "100.00", AuthorisationStatus.APPROVED, "now() + interval '7 days'");
        insertHold(cardId, sam, "50.00", AuthorisationStatus.APPROVED, "now() + interval '7 days'");
        insertHold(cardId, sam, "40.00", AuthorisationStatus.RELEASED, "now() + interval '7 days'");
        insertHold(cardId, sam, "80.00", AuthorisationStatus.APPROVED, "now() - interval '1 day'");

        AuthorisationResult attempt1 = issuerService.authorise(card, new BigDecimal("160.00"), "Bean Co");
        AuthorisationResult attempt2 = issuerService.authorise(card, new BigDecimal("150.00"), "Bean Co");

        assertThat(attempt1.status()).isEqualTo(AuthorisationStatus.DECLINED);
        assertThat(attempt2.status()).isEqualTo(AuthorisationStatus.APPROVED);
    }

    @Test
    void unknownCardIsDeclinedAndNothingSaved() {
        int rowsBefore = authorisationCount();

        AuthorisationResult result =
                issuerService.authorise(randomCardNumber(), new BigDecimal("10.00"), "Bean Co");

        assertThat(result.status()).isEqualTo(AuthorisationStatus.DECLINED);
        assertThat(result.declineReason()).isEqualTo("CARD_NOT_FOUND");
        assertThat(result.id()).isNull();
        assertThat(authorisationCount()).isEqualTo(rowsBefore);   // nothing saved
    }

    @Test
    void concurrentAuthorisationsOnlyOneApproved() throws Exception {
        int runs = 100;
        int runsThatClashed = 0;

        for (int run = 1; run <= runs; run++) {
            // fresh account every run, so runs can't affect each other
            long account = account(Bank.NAP, "CUSTOMER", null, "Sam " + run, "LIABILITY", false);
            issuerService.deposit(account, new BigDecimal("300.00"));
            String card = newCard(account);
            insertHold(cardIdOf(card), account, "100.00", AuthorisationStatus.APPROVED, "now() + interval '7 days'");

            long before = tx.retryCount();
            List<Object> results = race(
                    () -> issuerService.authorise(card, new BigDecimal("150.00"), "Bean Co"),
                    () -> issuerService.authorise(card, new BigDecimal("150.00"), "Bean Co"));
            if (tx.retryCount() > before) {
                runsThatClashed++;
            }

            assertThat(results).as("run %d: one approved", run)
                    .filteredOn(r -> r instanceof AuthorisationResult a && a.status() == AuthorisationStatus.APPROVED)
                    .hasSize(1);
            assertThat(results).as("run %d: one declined", run)
                    .filteredOn(r -> r instanceof AuthorisationResult a
                            && a.status() == AuthorisationStatus.DECLINED
                            && "INSUFFICIENT_FUNDS".equals(a.declineReason()))
                    .hasSize(1);
            assertThat(heldFor(account)).as("run %d", run).isEqualByComparingTo("250.00");
            assertThat(ledgerService.balance(account)).as("run %d", run).isEqualByComparingTo("300.00");
        }

        System.out.println("Issuer double spend: " + runsThatClashed + " of " + runs + " runs needed a retry");
    }

    @Test
    void declinesWithSystemErrorWhenRetriesRunOut() {
        SerializableTx alwaysClashes = mock(SerializableTx.class);
        when(alwaysClashes.run(any(), any()))
                .thenThrow(new RetriesExhaustedException("authorise", 5, null));
        IssuerService issuer = new IssuerService(jdbc, alwaysClashes, ledgerService);

        AuthorisationResult result = issuer.authorise(newCard(sam), new BigDecimal("50.00"), "Bean Co");

        assertThat(result.status()).isEqualTo(AuthorisationStatus.DECLINED);
        assertThat(result.declineReason()).isEqualTo("SYSTEM_ERROR");
        assertThat(result.id()).isNull();
        assertThat(heldFor(sam)).isEqualByComparingTo("0");
    }

    // ---------- capture ----------

    @Test
    void fullCaptureMovesTheMoney() {
        long payable = ledgerService.findInternalAccount(Bank.NAP, SystemAccount.PAYABLE_TO_NETWORK);
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = issuerService.authorise(newCard(sam), new BigDecimal("50.00"), "Bean Co").id();

        //check the change because tests COMMIT
        BigDecimal payableBefore = ledgerService.balance(payable);
        BigDecimal cashBefore = ledgerService.balance(cash);

        HoldResult result = issuerService.capture(authId, new BigDecimal("50.00"));

        assertThat(result.status()).isEqualTo(HoldOutcome.SUCCESS);
        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("150");
        assertThat(heldFor(sam)).isEqualByComparingTo("0");
        assertThat(ledgerService.balance(payable).subtract(payableBefore)).isEqualByComparingTo("50");
        assertThat(ledgerService.balance(cash)).isEqualByComparingTo(cashBefore);
    }

    @Test
    void partialCapture() {
        long payable = ledgerService.findInternalAccount(Bank.NAP, SystemAccount.PAYABLE_TO_NETWORK);
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = issuerService.authorise(newCard(sam), new BigDecimal("60.00"), "Bean Co").id();

        //check the change
        BigDecimal payableBefore = ledgerService.balance(payable);
        BigDecimal cashBefore = ledgerService.balance(cash);

        HoldResult result = issuerService.capture(authId, new BigDecimal("35.00"));

        assertThat(result.status()).isEqualTo(HoldOutcome.SUCCESS);
        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("165");
        assertThat(heldFor(sam)).isEqualByComparingTo("0");
        assertThat(ledgerService.balance(payable).subtract(payableBefore)).isEqualByComparingTo("35");
        assertThat(ledgerService.balance(cash)).isEqualByComparingTo(cashBefore);
    }

    @Test
    void alreadyCaptured() {
        long payable = ledgerService.findInternalAccount(Bank.NAP, SystemAccount.PAYABLE_TO_NETWORK);
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = issuerService.authorise(newCard(sam), new BigDecimal("50.00"), "Bean Co").id();

        //check the change
        BigDecimal payableBefore = ledgerService.balance(payable);
        BigDecimal cashBefore = ledgerService.balance(cash);

        HoldResult attempt1 = issuerService.capture(authId, new BigDecimal("50.00"));
        HoldResult attempt2 = issuerService.capture(authId, new BigDecimal("50.00"));

        assertThat(attempt1.status()).isEqualTo(HoldOutcome.SUCCESS);
        assertThat(attempt2.status()).isEqualTo(HoldOutcome.ALREADY_CAPTURED);
        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("150");
        assertThat(heldFor(sam)).isEqualByComparingTo("0");
        assertThat(ledgerService.balance(payable).subtract(payableBefore)).isEqualByComparingTo("50");
        assertThat(ledgerService.balance(cash)).isEqualByComparingTo(cashBefore);
    }

    @Test
    void tooMuch() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = issuerService.authorise(newCard(sam), new BigDecimal("50.00"), "Bean Co").id();
        assertCaptureRefused(authId, "60.00", HoldOutcome.EXCEEDS_HOLD);
    }

    @Test
    void alreadyReleased() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = insertHold(cardIdOf(newCard(sam)), sam, "50.00", AuthorisationStatus.RELEASED, "now() + interval '1 day'");
        assertCaptureRefused(authId, "50.00", HoldOutcome.ALREADY_RELEASED);
    }

    @Test
    void alreadyExpired() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        String card = newCard(sam);
        long authId = insertHold(cardIdOf(card), sam, "50.00", AuthorisationStatus.APPROVED, "now() - interval '1 day'");
        assertCaptureRefused(authId, "50.00", HoldOutcome.HOLD_EXPIRED);
    }

    @Test
    void alreadyDeclined() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = issuerService.authorise(newCard(sam), new BigDecimal("500.00"), "Bean Co").id();
        assertCaptureRefused(authId, "50.00", HoldOutcome.NOT_APPROVED);
    }

    @Test
    void unknownHoldState() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        assertCaptureRefused(-1, "50.00", HoldOutcome.NOT_FOUND);
    }

    // ---------- release ----------

    @Test
    void releaseHold() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long payable = ledgerService.findInternalAccount(Bank.NAP, SystemAccount.PAYABLE_TO_NETWORK);
        long authId = issuerService.authorise(newCard(sam), new BigDecimal("50.00"), "Bean Co").id();

        //check the change because tests COMMIT
        BigDecimal payableBefore = ledgerService.balance(payable);
        BigDecimal cashBefore = ledgerService.balance(cash);

        HoldResult result = issuerService.release(authId);

        assertThat(result.status()).isEqualTo(HoldOutcome.SUCCESS);
        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("200");
        assertThat(heldFor(sam)).isEqualByComparingTo("0");
        assertThat(ledgerService.balance(payable).subtract(payableBefore)).isEqualByComparingTo("0");
        assertThat(ledgerService.balance(cash)).isEqualByComparingTo(cashBefore);
    }

    @Test
    void releaseAfterCapture() {
        long authId = depositAndHold("200.00", "50.00");
        issuerService.capture(authId, new BigDecimal("50.00"));

        assertRefused(() -> issuerService.release(authId), HoldOutcome.ALREADY_CAPTURED);
        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("150");   // the charge still stands
    }

    @Test
    void doubleRelease() {
        long authId = depositAndHold("200.00", "50.00");
        issuerService.release(authId);

        assertRefused(() -> issuerService.release(authId), HoldOutcome.ALREADY_RELEASED);
    }

    @Test
    void captureAgainstRelease_exactlyOneWins() throws Exception {
        int runs = 100;
        int captureWins = 0;
        int runsThatClashed = 0;

        for (int run = 1; run <= runs; run++) {
            long account = account(Bank.NAP, "CUSTOMER", null, "Sam " + run, "LIABILITY", false);
            issuerService.deposit(account, new BigDecimal("200.00"));
            long authId = issuerService.authorise(newCard(account), new BigDecimal("50.00"), "Bean Co").id();

            long before = tx.retryCount();
            List<Object> results = race(
                    () -> issuerService.capture(authId, new BigDecimal("50.00")),
                    () -> issuerService.release(authId));
            if (tx.retryCount() > before) runsThatClashed++;

            HoldResult capture = (HoldResult) results.get(0);
            HoldResult release = (HoldResult) results.get(1);

            if (capture.status() == HoldOutcome.SUCCESS) {
                captureWins++;
                // If CAPTURE wins then RELEASE must say ALREADY_CAPTURED
                // The accounts balance will be 150. Held 0
                assertThat(release.status()).as("run %d", run).isEqualTo(HoldOutcome.ALREADY_CAPTURED);
                assertThat(ledgerService.balance(account)).isEqualByComparingTo("150");
            } else {
                // If RELEASE wins then CAPTURE must say ALREADY_RELEASED
                // RELEASE should return success
                // The accounts balance will be 200. Held 0
                assertThat(capture.status()).as("run %d", run).isEqualTo(HoldOutcome.ALREADY_RELEASED);
                assertThat(release.status()).as("run %d", run).isEqualTo(HoldOutcome.SUCCESS);
                assertThat(ledgerService.balance(account)).isEqualByComparingTo("200");
            }
            // Held should be 0. It was either captured (moved) or released (freed).
            assertThat(heldFor(account)).isEqualByComparingTo("0");
        }

        System.out.println("Capture vs release: capture won " + captureWins + " of " + runs
                + ", " + runsThatClashed + " runs needed a retry");
    }

    // ---------- triggers ----------

    @Test
    void cannotAddPostingToCommittedEntry() {
        //Deposit
        long depositId = issuerService.deposit(sam, new BigDecimal("200.00"));

        //Find the entry
        long entryId = depositEntryId(depositId);

        //Manual SQL tries to add a line to the old entry
        assertThatThrownBy(() -> jdbc.sql("""
        INSERT INTO ledger_posting (entry_id, account_id, amount, currency)
        VALUES (?, ?, ?, 'AUD')""")
                .params(entryId, sam, new BigDecimal("10.00"))
                .update())
                .hasMessageContaining("already committed");

        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("200");
    }


    // ---------- helpers ----------

    /** Starts both operations at the same moment on two threads. Returns each result, or the exception it threw. */
    private static List<Object> race(Callable<Object> a, Callable<Object> b) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Object> fa = pool.submit(() -> {
                go.await();
                return outcome(a);
            });
            Future<Object> fb = pool.submit(() -> {
                go.await();
                return outcome(b);
            });
            go.countDown();
            return List.of(fa.get(30, TimeUnit.SECONDS), fb.get(30, TimeUnit.SECONDS));
        }
    }

    private static Object outcome(Callable<Object> work) {
        try {
            return work.call();
        } catch (Exception e) {
            return e;
        }
    }

    /** The ledger entry that a deposit created. */
    private long depositEntryId(long depositId) {
        return jdbc.sql("""
            SELECT id FROM ledger_entry
            WHERE bank = 'NAP' AND cause_kind = 'DEPOSIT' AND cause_id = ?""")
                .param(depositId)
                .query(Long.class)
                .single();
    }

    /** Runs an action that must be refused, and checks that no money or hold changed. */
    private void assertRefused(Supplier<HoldResult> action, HoldOutcome reason) {
        long payable = ledgerService.findInternalAccount(Bank.NAP, SystemAccount.PAYABLE_TO_NETWORK);
        BigDecimal samBefore = ledgerService.balance(sam);
        BigDecimal heldBefore = heldFor(sam);
        BigDecimal payableBefore = ledgerService.balance(payable);
        BigDecimal cashBefore = ledgerService.balance(cash);

        assertThat(action.get().status()).isEqualTo(reason);

        assertThat(ledgerService.balance(sam)).isEqualByComparingTo(samBefore);
        assertThat(heldFor(sam)).isEqualByComparingTo(heldBefore);
        assertThat(ledgerService.balance(payable)).isEqualByComparingTo(payableBefore);
        assertThat(ledgerService.balance(cash)).isEqualByComparingTo(cashBefore);
    }

    /** Deposits money for Sam and places a hold. Returns the authorisation id. */
    private long depositAndHold(String deposit, String hold) {
        issuerService.deposit(sam, new BigDecimal(deposit));
        return issuerService.authorise(newCard(sam), new BigDecimal(hold), "Bean Co").id();
    }

    /** Tries a capture that must be refused, and checks that no money or hold changed. */
    private void assertCaptureRefused(long authId, String amount, HoldOutcome reason) {
        long payable = ledgerService.findInternalAccount(Bank.NAP, SystemAccount.PAYABLE_TO_NETWORK);
        BigDecimal samBefore = ledgerService.balance(sam);
        BigDecimal heldBefore = heldFor(sam);
        BigDecimal payableBefore = ledgerService.balance(payable);
        BigDecimal cashBefore = ledgerService.balance(cash);

        assertThat(issuerService.capture(authId, new BigDecimal(amount)).status()).isEqualTo(reason);

        assertThat(ledgerService.balance(sam)).isEqualByComparingTo(samBefore);
        assertThat(heldFor(sam)).isEqualByComparingTo(heldBefore);
        assertThat(ledgerService.balance(payable)).isEqualByComparingTo(payableBefore);
        assertThat(ledgerService.balance(cash)).isEqualByComparingTo(cashBefore);
    }

    /**
     * Inserts a hold row directly, to set up a scenario without capture or release code.
     * expiresAtSql is SQL text, such as "now() + interval '1 day'" or "now() - interval '1 day'".
     */
    private long insertHold(long cardId, long accountId, String amount,
                            AuthorisationStatus status, String expiresAtSql) {
        return jdbc.sql("""
            INSERT INTO issuer_authorisation
                (card_id, ledger_account_id, amount, currency, merchant, status, expires_at)
            VALUES (?, ?, ?, 'AUD', 'Test setup', ?, %s)
            RETURNING id""".formatted(expiresAtSql))
                .params(cardId, accountId, new BigDecimal(amount), status.name())
                .query(Long.class)
                .single();
    }

    private long cardIdOf(String cardNumber) {
        return jdbc.sql("SELECT id FROM issuer_card WHERE card_number = ?")
                .param(cardNumber)
                .query(Long.class)
                .single();
    }

    long account(Bank bank, String category, String code, String name, String type, boolean allowNegative) {
        return jdbc.sql("""
                INSERT INTO ledger_account (bank, category, code, name, account_type, currency, allow_negative)
                VALUES (?, ?, ?, ?, ?, 'AUD', ?)
                RETURNING id""")
                .params(bank.name(), category, code, name, type, allowNegative)
                .query(Long.class).single();
    }

    private int countEntries(long depositId) {
        int entries = jdbc.sql("""
        SELECT count(*) FROM ledger_entry
        WHERE bank = 'NAP' AND cause_kind = 'DEPOSIT' AND cause_id = ?""")
                .param(depositId)
                .query(Integer.class)
                .single();
        return entries;
    }

    /** A new cardholder and card for this account. Returns the card number. */
    private String newCard(long accountId) {
        long cardholderId = jdbc.sql("INSERT INTO issuer_cardholder (name) VALUES ('Sam') RETURNING id")
                .query(Long.class).single();
        String number = randomCardNumber();
        jdbc.sql("INSERT INTO issuer_card (cardholder_id, ledger_account_id, card_number) VALUES (?, ?, ?)")
                .params(cardholderId, accountId, number)
                .update();
        return number;
    }

    /** 16 random digits. These tests commit, so every card number must be new. */
    private static String randomCardNumber() {
        return String.format("%016d", ThreadLocalRandom.current().nextLong(10_000_000_000_000_000L));
    }

    /** Total of the account's active holds, read through the view like the real code. */
    private BigDecimal heldFor(long accountId) {
        return jdbc.sql("SELECT coalesce(sum(amount), 0) FROM issuer_active_hold WHERE ledger_account_id = ?")
                .param(accountId)
                .query(BigDecimal.class)
                .single();
    }

    private int authorisationCount() {
        return jdbc.sql("SELECT count(*) FROM issuer_authorisation").query(Integer.class).single();
    }
}