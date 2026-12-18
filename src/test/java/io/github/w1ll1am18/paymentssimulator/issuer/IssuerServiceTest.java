package io.github.w1ll1am18.paymentssimulator.issuer;

import io.github.w1ll1am18.paymentssimulator.PostgresTestConfig;
import io.github.w1ll1am18.paymentssimulator.ledger.LedgerService;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.Bank;
import io.github.w1ll1am18.paymentssimulator.ledger.enums.SystemAccount;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Import(PostgresTestConfig.class)
class IssuerServiceTest {

    @Autowired
    IssuerService issuerService;
    @Autowired
    LedgerService ledgerService;
    @Autowired
    JdbcClient jdbc;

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

    // ---------- helpers ----------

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
}