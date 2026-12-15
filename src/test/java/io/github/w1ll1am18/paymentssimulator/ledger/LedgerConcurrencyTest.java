package io.github.w1ll1am18.paymentssimulator.ledger;

import io.github.w1ll1am18.paymentssimulator.PostgresTestConfig;
import io.github.w1ll1am18.paymentssimulator.ledger.exceptions.InsufficientFundsException;
import io.github.w1ll1am18.paymentssimulator.ledger.records.Entry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proof for decisions 6 (concurrency) and 8 (idempotency, ledger half).
 *
 * Every run FORCES the worst case instead of hoping for it: both threads read the balance,
 * then wait at a barrier until the other has read too, and only then write. So both
 * transactions always start from the same snapshot. Without the barrier the threads often
 * don't overlap at all, and the test passes without testing anything.
 *
 * Not @Transactional on purpose: each thread needs its own transaction.
 */
@SpringBootTest
@Import(PostgresTestConfig.class)
class LedgerConcurrencyTest {

    static final int RUNS = 100;

    @Autowired SerializableTx tx;
    @Autowired LedgerService ledger;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager txManager;

    LedgerFixture fx;
    long cash;
    long payable;

    @BeforeEach
    void setUp() {
        fx = new LedgerFixture(jdbc, txManager);
        cash = fx.newInternal("ASSET");
        payable = fx.newInternal("LIABILITY");
    }

    /** Two 150 captures against 200. Exactly one goes through, every time. */
    @Test
    void twoCapturesAgainstOneBalance_exactlyOneSucceeds() throws Exception {
        Map<Long, Integer> runsByRetries = new TreeMap<>();

        for (int run = 1; run <= RUNS; run++) {
            long sam = fx.newCustomer("Sam " + run);
            fx.deposit(sam, cash, "200.00");
            CyclicBarrier bothRead = new CyclicBarrier(2);
            long before = tx.retryCount();

            List<Object> results = race(
                    captureOverlapping(fx.capture(fx.nextCauseId(), sam, payable, "150.00"), sam, bothRead),
                    captureOverlapping(fx.capture(fx.nextCauseId(), sam, payable, "150.00"), sam, bothRead));

            long retries = tx.retryCount() - before;
            runsByRetries.merge(retries, 1, Integer::sum);

            assertThat(results).as("run %d: one capture posted", run)
                    .filteredOn(r -> r instanceof Long).hasSize(1);
            assertThat(results).as("run %d: the other refused after its retry", run)
                    .filteredOn(r -> r instanceof InsufficientFundsException).hasSize(1);
            assertThat(ledger.balance(sam)).as("run %d", run).isEqualByComparingTo("50.00");
            assertThat(retries).as("run %d: the clash must actually happen", run).isGreaterThanOrEqualTo(1);
        }

        System.out.println("Double spend, " + RUNS + " runs. {retries in the run=number of runs}: " + runsByRetries);
    }

    /** The bug SERIALIZABLE prevents: same scenario at READ COMMITTED, both captures go through. */
    @Test
    void withoutSerializable_bothCapturesGoThrough() throws Exception {
        int runs = 20; // the result doesn't vary, so fewer runs are enough
        int overspent = 0;

        for (int run = 1; run <= runs; run++) {
            long sam = fx.newCustomer("Sam unsafe " + run);
            fx.deposit(sam, cash, "200.00");
            CyclicBarrier bothRead = new CyclicBarrier(2);

            race(unsafeCapture(sam, bothRead), unsafeCapture(sam, bothRead));

            if (ledger.balance(sam).signum() < 0) {
                overspent++;
            }
        }

        System.out.println("READ COMMITTED: " + overspent + " of " + runs + " runs overspent (balance minus 100)");
        assertThat(overspent).isEqualTo(runs);
    }

    /** Decision 8: the same capture posted twice at once. One entry, and both callers get its ID. */
    @Test
    void sameCaptureTwiceAtOnce_postedOnce() throws Exception {
        int runsThatClashed = 0;

        for (int run = 1; run <= RUNS; run++) {
            long sam = fx.newCustomer("Sam dup " + run);
            fx.deposit(sam, cash, "200.00");
            long causeId = fx.nextCauseId();
            CyclicBarrier bothRead = new CyclicBarrier(2);
            long before = tx.retryCount();

            List<Object> results = race(
                    captureOverlapping(fx.capture(causeId, sam, payable, "150.00"), sam, bothRead),
                    captureOverlapping(fx.capture(causeId, sam, payable, "150.00"), sam, bothRead));

            if (tx.retryCount() > before) {
                runsThatClashed++;
            }
            assertThat(results).as("run %d: both callers succeed", run).allMatch(r -> r instanceof Long);
            assertThat(results.get(0)).as("run %d: same entry ID", run).isEqualTo(results.get(1));
            assertThat(fx.entriesFor(causeId)).as("run %d: posted once", run).isEqualTo(1);
            assertThat(ledger.balance(sam)).as("run %d", run).isEqualByComparingTo("50.00");
        }

        System.out.println("Same cause twice, " + RUNS + " runs. Went through the 40001 and retry path in "
                + runsThatClashed + " runs.");
    }

    /**
     * Measurement, not a pass or fail on retries: captures on two DIFFERENT accounts don't really clash,
     * but Postgres may still cancel one. It tracks reads by index page, not by exact row, and two
     * accounts created together sit on the same page. Expect a retry in most runs on a small test
     * database. This is the "cancels transactions that wouldn't really have conflicted" trade off.
     */
    @Test
    void capturesOnDifferentAccounts_measureRetries() throws Exception {
        int runsWithRetries = 0;

        for (int run = 1; run <= RUNS; run++) {
            long sam = fx.newCustomer("Sam " + run);
            long alex = fx.newCustomer("Alex " + run);
            fx.deposit(sam, cash, "200.00");
            fx.deposit(alex, cash, "200.00");
            CyclicBarrier bothRead = new CyclicBarrier(2);
            long before = tx.retryCount();

            List<Object> results = race(
                    captureOverlapping(fx.capture(fx.nextCauseId(), sam, payable, "150.00"), sam, bothRead),
                    captureOverlapping(fx.capture(fx.nextCauseId(), alex, payable, "150.00"), alex, bothRead));

            if (tx.retryCount() > before) {
                runsWithRetries++;
            }
            assertThat(results).as("run %d: both succeed, retried or not", run).allMatch(r -> r instanceof Long);
        }

        System.out.println("Different accounts, " + RUNS + " runs. Runs with at least one retry: " + runsWithRetries);
    }

    // ---------- helpers ----------

    /**
     * One capture through the retry wrapper. Reads the balance first (as a real balance check would),
     * then on the FIRST attempt only, waits until the other thread has read too.
     * A retry runs alone, so it must not wait at the barrier.
     */
    private Callable<Object> captureOverlapping(Entry entry, long customer, CyclicBarrier bothRead) {
        AtomicBoolean firstAttempt = new AtomicBoolean(true);
        return () -> tx.run("test capture", () -> {
            ledger.balance(customer);
            if (firstAttempt.getAndSet(false)) {
                await(bothRead);
            }
            return ledger.post(entry);
        });
    }

    /** What a capture would do with no protection. Plain SQL, because post() now refuses READ COMMITTED. */
    private Callable<Object> unsafeCapture(long customer, CyclicBarrier bothRead) {
        TransactionTemplate readCommitted = new TransactionTemplate(txManager); // Postgres default isolation
        return () -> readCommitted.execute(status -> {
            BigDecimal shown = ledger.balance(customer); // both threads see 200
            await(bothRead);
            if (shown.compareTo(new BigDecimal("150.00")) < 0) {
                return "declined";
            }
            fx.insertCaptureRaw(fx.nextCauseId(), customer, payable, "150.00");
            return "approved";
        });
    }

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

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("the other thread never reached the barrier", e);
        }
    }
}
