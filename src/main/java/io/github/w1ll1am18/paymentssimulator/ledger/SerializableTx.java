package io.github.w1ll1am18.paymentssimulator.ledger;

import io.github.w1ll1am18.paymentssimulator.ledger.exceptions.RetriesExhaustedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Runs a whole business operation in a SERIALIZABLE transaction, and runs it again
 * in a fresh transaction when Postgres cancels it because it clashed with another one.
 * See decision 6 in decision-notes.md.
 */
@Component
public class SerializableTx {

    static final int MAX_ATTEMPTS = 5;
    static final long BASE_DELAY_MS = 10;   // waits between attempts: 10, 20, 40, 80 ms
    static final long MAX_JITTER_MS = 10;   // plus 0 to 10 ms random so two clashing requests don't line up again

    // The Retryable states, 40001 serialization_failure, 40P01 deadlock_detected. Nothing else is retried.
    private static final Set<String> RETRYABLE_STATES = Set.of("40001", "40P01");

    private static final Logger log = LoggerFactory.getLogger(SerializableTx.class);

    private final TransactionTemplate template;
    private final JdbcClient jdbc;
    private final AtomicLong retries = new AtomicLong();

    public SerializableTx(PlatformTransactionManager txManager, JdbcClient jdbc) {
        this.template = new TransactionTemplate(txManager);
        this.template.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        this.jdbc = jdbc;
    }

    public <T> T run(String operation, Supplier<T> work) {
        // Each RETRY has to START the transaction. If one is already open, a cancelled attempt
        // would leave that outer transaction dead, and the next attempt would run inside it.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(operation
                    + ": called inside an existing transaction. SerializableTx must be the outermost call.");
        }

        RuntimeException lastClash = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                // execute() begins, runs the work, and commits. A 40001 often surfaces at commit,
                // which is still inside execute(), so this catch sees it. Any throwable in work will be caught here
                return template.execute(status -> work.get());
            } catch (RuntimeException e) {
                if (!isRetryable(e)) {
                    throw e;   //Any other runtime exception other than a retry exception means business outcome or bug: already rolled back, never retried
                }
                lastClash = e;
                if (attempt == MAX_ATTEMPTS) {
                    break;
                }
                retries.incrementAndGet();
                long waitMs = (BASE_DELAY_MS << (attempt - 1)) + ThreadLocalRandom.current().nextLong(MAX_JITTER_MS + 1);
                log.debug("{}: attempt {} cancelled by a clash, retrying in {} ms", operation, attempt, waitMs);
                sleep(waitMs, operation);
            }
        }
        throw new RetriesExhaustedException(operation, MAX_ATTEMPTS, lastClash);
    }

    /**
     * Call at the start of any code that checks a balance. Asks Postgres itself, not Spring,
     * so a caller that skipped run() (plain @Transactional, READ COMMITTED) is refused
     * instead of silently bringing the double spend back.
     */
    public void requireSerializable() {
        String level = jdbc.sql("SELECT current_setting('transaction_isolation')")
                .query(String.class)
                .single();
        if (!"serializable".equals(level)) {
            throw new IllegalStateException("balance checks must run SERIALIZABLE, but this transaction is "
                    + level + ". Run the operation through SerializableTx.run().");
        }
    }

    /** Retries since startup. Read it before and after a test run to count retries for that run. */
    public long retryCount() {
        return retries.get();
    }

    // Spring wraps the driver's error differently depending on where it happened
    // (a statement vs the commit), so check the SQL state on the original SQLException.
    static boolean isRetryable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && RETRYABLE_STATES.contains(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private static void sleep(long ms, String operation) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(operation + ": interrupted while waiting to retry", e);
        }
    }
}
