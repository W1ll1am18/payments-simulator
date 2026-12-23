package io.github.w1ll1am18.paymentssimulator.issuer;

import io.github.w1ll1am18.paymentssimulator.PostgresTestConfig;
import io.github.w1ll1am18.paymentssimulator.ledger.LedgerService;
import io.github.w1ll1am18.paymentssimulator.ledger.SerializableTx;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.SystemAccount;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    // ---------- capture ----------

    @Test
    void fullCaptureMovesTheMoney() {
        long payable = ledgerService.findInternalAccount(Bank.NAP, SystemAccount.PAYABLE_TO_NETWORK);
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = issuerService.authorise(newCard(sam), new BigDecimal("50.00"), "Bean Co").id();

        //check the change because tests COMMIT
        BigDecimal payableBefore = ledgerService.balance(payable);
        BigDecimal cashBefore = ledgerService.balance(cash);

        CaptureResult result = issuerService.capture(authId, new BigDecimal("50.00"));

        assertThat(result.status()).isEqualTo(CaptureStatus.SUCCESS);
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

        CaptureResult result = issuerService.capture(authId, new BigDecimal("35.00"));

        assertThat(result.status()).isEqualTo(CaptureStatus.SUCCESS);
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

        CaptureResult attempt1 = issuerService.capture(authId, new BigDecimal("50.00"));
        CaptureResult attempt2= issuerService.capture(authId, new BigDecimal("50.00"));

        assertThat(attempt1.status()).isEqualTo(CaptureStatus.SUCCESS);
        assertThat(attempt2.status()).isEqualTo(CaptureStatus.ALREADY_CAPTURED);
        assertThat(ledgerService.balance(sam)).isEqualByComparingTo("150");
        assertThat(heldFor(sam)).isEqualByComparingTo("0");
        assertThat(ledgerService.balance(payable).subtract(payableBefore)).isEqualByComparingTo("50");
        assertThat(ledgerService.balance(cash)).isEqualByComparingTo(cashBefore);
    }

    @Test
    void tooMuch() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = issuerService.authorise(newCard(sam), new BigDecimal("50.00"), "Bean Co").id();
        assertCaptureRefused(authId, "60.00", CaptureStatus.EXCEEDS_HOLD);
    }

    @Test
    void alreadyReleased() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = insertHold(cardIdOf(newCard(sam)), sam, "50.00", AuthorisationStatus.RELEASED, "now() + interval '1 day'");
        assertCaptureRefused(authId, "50.00", CaptureStatus.ALREADY_RELEASED);
    }

    @Test
    void alreadyExpired() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        String card = newCard(sam);
        long authId = insertHold(cardIdOf(card), sam, "50.00", AuthorisationStatus.APPROVED, "now() - interval '1 day'");
        assertCaptureRefused(authId, "50.00", CaptureStatus.HOLD_EXPIRED);
    }

    @Test
    void alreadyDeclined() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        long authId = issuerService.authorise(newCard(sam), new BigDecimal("500.00"), "Bean Co").id();
        assertCaptureRefused(authId, "50.00", CaptureStatus.NOT_APPROVED);
    }

    @Test
    void unknownHoldState() {
        issuerService.deposit(sam, new BigDecimal("200.00"));
        assertCaptureRefused(-1, "50.00", CaptureStatus.NOT_FOUND);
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

    /** Tries a capture that must be refused, and checks that no money or hold changed. */
    private void assertCaptureRefused(long authId, String amount, CaptureStatus reason) {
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