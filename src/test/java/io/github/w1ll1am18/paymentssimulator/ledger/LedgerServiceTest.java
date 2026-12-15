package io.github.w1ll1am18.paymentssimulator.ledger;

import io.github.w1ll1am18.paymentssimulator.PostgresTestConfig;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;
import io.github.w1ll1am18.paymentssimulator.ledger.exceptions.InsufficientFundsException;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Cause;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Entry;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Posting;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Import(PostgresTestConfig.class)
@Transactional(isolation = Isolation.SERIALIZABLE)          // post() refuses anything weaker
class LedgerServiceTest {

    @Autowired LedgerService ledger;
    @Autowired JdbcClient jdbc;

    long sam, cash, payable, beanCo;

    @BeforeEach
    void setUp() {
        sam     = account(Bank.NAP,     "CUSTOMER", null,                 "Sam's account",      "LIABILITY", false);
        cash    = account(Bank.NAP,     "INTERNAL", "CASH",               "Cash",               "ASSET",     true);
        payable = account(Bank.NAP,     "INTERNAL", "PAYABLE_TO_NETWORK", "Payable to network", "LIABILITY", true);
        beanCo  = account(Bank.EASTPAC, "MERCHANT", null,                 "Bean Co's account",  "LIABILITY", false);
    }

    // ---------- posting and balances ----------

    @Test
    void depositIncreasesBalance() {
        ledger.post(entry(Cause.deposit(1), cash, sam, "200"));

        assertThat(ledger.balance(sam)).isEqualByComparingTo("200");    // shown as a person sees it
        assertThat(ledger.balance(cash)).isEqualByComparingTo("200");
    }

    @Test
    void withdrawalWithinBalanceIsAccepted() {
        ledger.post(entry(Cause.deposit(1), cash, sam, "200"));
        ledger.post(entry(Cause.capture(7), sam, payable, "150"));

        assertThat(ledger.balance(sam)).isEqualByComparingTo("50");
        assertThat(ledger.balance(payable)).isEqualByComparingTo("150");  // NAP now owes the network 150
    }

    @Test
    void withdrawalBeyondBalanceIsRejected() {
        ledger.post(entry(Cause.deposit(1), cash, sam, "200"));
        ledger.post(entry(Cause.capture(7), sam, payable, "150"));

        assertThatThrownBy(() -> ledger.post(entry(Cause.capture(8), sam, payable, "150")))
                .isInstanceOf(InsufficientFundsException.class)
                .hasMessageContaining("would go below zero");

        assertThat(ledger.balance(sam)).isEqualByComparingTo("50");      // unchanged by the rejected attempt
    }

    @Test
    void internalAccountMayGoNegative() {
        // Settlement paid out before any cash arrived: fine for a bank's own account
        ledger.post(entry(Cause.settlement(1), payable, cash, "100"));

        assertThat(ledger.balance(cash)).isEqualByComparingTo("-100");
    }

    // ---------- idempotency ----------

    @Test
    void sameCausePostedTwiceReturnsSameEntry() {
        long first  = ledger.post(entry(Cause.deposit(1), cash, sam, "200"));
        long second = ledger.post(entry(Cause.deposit(1), cash, sam, "200"));

        assertThat(second).isEqualTo(first);
        assertThat(ledger.balance(sam)).isEqualByComparingTo("200");      // not 400
    }

    @Test
    void retryOfPostedCauseSucceedsEvenAfterBalanceDropped() {
        ledger.post(entry(Cause.deposit(1), cash, sam, "200"));
        long capture = ledger.post(entry(Cause.capture(7), sam, payable, "150"));
        ledger.post(entry(Cause.capture(8), sam, payable, "50"));        // Sam is now at 0

        // A retry of capture 7 must return the original entry, not fail for insufficient funds
        assertThat(ledger.post(entry(Cause.capture(7), sam, payable, "150"))).isEqualTo(capture);
        assertThat(ledger.balance(sam)).isEqualByComparingTo("0");
    }

    // ---------- validation in Java ----------

    @Test
    void accountFromAnotherBankIsRejected() {
        assertThatThrownBy(() -> ledger.post(entry(Cause.capture(7), sam, beanCo, "50")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("belongs to EASTPAC");
    }

    @Test
    void unknownAccountIsRejected() {
        assertThatThrownBy(() -> ledger.post(entry(Cause.deposit(1), cash, 999_999L, "200")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not exist");
    }

    @Test
    void currencyMismatchIsRejected() {
        Entry usdEntry = new Entry(Bank.NAP, Cause.deposit(1), "USD",
                List.of(new Posting(cash, new BigDecimal("200")), new Posting(sam, new BigDecimal("-200"))),
                null);

        assertThatThrownBy(() -> ledger.post(usdEntry))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is in AUD");
    }

    // ---------- design rule: post() needs a caller's transaction ----------

    @Test
    void postRequiresACallerTransaction() {
        TestTransaction.end();   // ends (and rolls back) this test's transaction early

        assertThatThrownBy(() -> ledger.post(entry(Cause.deposit(1), cash, sam, "200")))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // ---------- helpers ----------

    long account(Bank bank, String category, String code, String name, String type, boolean allowNegative) {
        return jdbc.sql("""
                INSERT INTO ledger_account (bank, category, code, name, account_type, currency, allow_negative)
                VALUES (?, ?, ?, ?, ?, 'AUD', ?)
                RETURNING id""")
                .params(bank.name(), category, code, name, type, allowNegative)
                .query(Long.class).single();
    }

    // A two line NAP entry in AUD: debit one account, credit the other, same amount.
    Entry entry(Cause cause, long debitAccount, long creditAccount, String amount) {
        BigDecimal value = new BigDecimal(amount);
        return new Entry(Bank.NAP, cause, "AUD",
                List.of(new Posting(debitAccount, value), new Posting(creditAccount, value.negate())),
                null);
    }
}