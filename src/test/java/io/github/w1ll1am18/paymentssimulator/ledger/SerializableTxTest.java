package io.github.w1ll1am18.paymentssimulator.ledger;

import io.github.w1ll1am18.paymentssimulator.PostgresTestConfig;
import io.github.w1ll1am18.paymentssimulator.ledger.exceptions.InsufficientFundsException;
import io.github.w1ll1am18.paymentssimulator.ledger.exceptions.RetriesExhaustedException;
import io.github.w1ll1am18.paymentssimulator.ledger.SerializableTx;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Quick checks of the retry rules. No threads: a clash is simulated by throwing
 * an SQLException with the clash's SQL state.
 * Not @Transactional on purpose: SerializableTx refuses to run inside an existing transaction.
 */
@SpringBootTest
@Import(PostgresTestConfig.class)
class SerializableTxTest {

    @Autowired SerializableTx tx;
    @Autowired LedgerService ledger;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager txManager;

    @Test
    void givesUpAfterFiveClashes() {
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> tx.run("always clashes", () -> {
            calls.incrementAndGet();
            throw new RuntimeException(new SQLException("simulated clash", "40001"));
        }))
                .isInstanceOf(RetriesExhaustedException.class)
                .hasRootCauseInstanceOf(SQLException.class);

        assertThat(calls).hasValue(5);
    }

    @Test
    void retriesADeadlockThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();

        String result = tx.run("deadlock once", () -> {
            if (calls.incrementAndGet() == 1) {
                throw new RuntimeException(new SQLException("simulated deadlock", "40P01"));
            }
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(calls).hasValue(2);
    }

    @Test
    void neverRetriesOtherFailures() {
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> tx.run("not a clash", () -> {
            calls.incrementAndGet();
            throw new InsufficientFundsException("test"); // rename here if you rename the exception
        })).isInstanceOf(InsufficientFundsException.class);

        assertThat(calls).hasValue(1);
    }

    @Test
    void refusesToRunInsideAnotherTransaction() {
        TransactionTemplate outer = new TransactionTemplate(txManager);

        assertThatThrownBy(() -> outer.executeWithoutResult(status -> tx.run("nested", () -> 1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("outermost");
    }

    @Test
    void postRefusesToRunUnderReadCommitted() {
        LedgerFixture fx = new LedgerFixture(jdbc, txManager);
        long cash = fx.newInternal("ASSET");
        long payable = fx.newInternal("LIABILITY");
        long sam = fx.newCustomer("Sam");
        fx.deposit(sam, cash, "200.00");
        long causeId = fx.nextCauseId();

        // Plain transaction, Postgres default isolation (READ COMMITTED): skips the retry wrapper.
        TransactionTemplate readCommitted = new TransactionTemplate(txManager);

        assertThatThrownBy(() -> readCommitted.executeWithoutResult(status ->
                ledger.post(fx.capture(causeId, sam, payable, "50.00"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SERIALIZABLE");

        assertThat(fx.entriesFor(causeId)).isZero();
        assertThat(ledger.balance(sam)).isEqualByComparingTo("200.00");
    }
}
