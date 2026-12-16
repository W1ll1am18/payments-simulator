# Decision Notes: Payments Simulator

Rough notes written while building. At the end of each milestone they get polished into final log entries (Problem, Options, Choice, Trade off, Proof). Target: about 10 logged decisions for the whole project.

## Planned entries

| # | Entry | Status |
|---|---|---|
| 1 | Ledger design: double entry with calculated balances (headline decision) | Rough note done |
| 2 | How money is stored | Rough note done; V3 migration done |
| 3 | Audit trail | Rough note done |
| 4 | Where rules are enforced | Rough note done |
| 5 | Holds outside the ledger | Rough note done 16 Dec, including expiry |
| 6 | Concurrency control for balance checks (headline decision) | Rough note done; wrapper and tests built; proof measured; mini mock done 16 Dec |
| 7 | Architecture: modular monolith and in process message bus | To write |
| 8 | Idempotency (headline decision) | Rough note done for the ledger half; proof measured; request keys in milestone 2 |
| 9 | Payment status as a state machine | Milestone 1, next gate |
| 10 | Timeouts, retries and reversals | Milestone 2 |

## Rough notes

### 1. Ledger design
Problem: track balances so they are always correct and explainable.
Options: balance column; balance column plus transaction log; double entry ledger with balances calculated from postings.
Choice: double entry. Every entry's lines sum to zero, so money cannot be created or lost, and the database enforces it. Balances are calculated, so they cannot drift from the history, and past balances can be calculated.
Trade off: more rows and more complex writes; adding up postings gets slower as history grows (fix later with a cached balance checked against the sum).
Proof: 18 schema tests passing against real Postgres (Testcontainers), including balanced, single posting, empty and unbalanced entries; Sam's postings sum to minus 150, shown as 150.

### 2. How money is stored
Problem: money must be exact; fractions of a cent must never be silently rounded into or out of existence.
Options: NUMERIC(19,2); NUMERIC(19,4) with a cents check; BIGINT cents.
Choice: NUMERIC(19,2), because AUD has 2 decimal places and it avoids converting by 100 everywhere. Java rejects any amount with more than 2 decimal places (setScale with UNNECESSARY), because Postgres silently rounds extra decimals on insert. HALF_EVEN is used only when calculating fees.
Trade off: the database alone cannot catch extra decimals, so correctness depends on every write going through LedgerService.
Proof: schema test databaseRoundsExtraDecimals documents that Postgres rounds 50.005 to 50.01 silently. EntryTest.postingRejectsMoreThanTwoDecimalPlaces shows Java rejects 10.499 before it reaches the database.

### 3. Audit trail
Problem: money history must be trustworthy evidence: complete, explainable (what, when, why) and impossible to quietly change.
Options: allow edits with no history; allow edits and copy old values into a history table; append only tables with corrections as reversing entries.
Choice: append only, enforced by database triggers on ledger_entry and ledger_posting. The ledger is the history, so they can never disagree, and corrections appear as visible reversing entries. Every entry records when (created_at) and why (cause_kind, cause_id).
Trade off: no quick fixes (a correction needs a reversing entry plus a correct one); data grows forever; no record of who made a change; a database superuser could still disable the triggers. The ledger holds no personal details, so deletion requests don't conflict with it.
Proof: schema tests show UPDATE and DELETE are rejected on ledger_posting, UPDATE on ledger_entry, and TRUNCATE on ledger_posting (part of the 18 passing tests). Later: a reversal test where the balance returns to its starting value and both entries remain.

### 4. Where rules are enforced
Problem: the money rules (balanced entries, one bank's books per entry, matching currency, append only, whole cents) must never be broken, whatever writes the data.
Options: database only (constraints and triggers); application only (Java); both.
Choice: both. The database is the last line of defence: it holds even if data arrives through manual SQL, a future module that skips LedgerService, or a bug. Java checks first and fails earlier with clearer errors. Some rules can only live in Java: rejecting extra decimals (Postgres rounds them silently) and checking available balance against holds. The frontend only gives friendly feedback; it is never relied on, because anyone can bypass it.
Insufficient funds: the ledger's balance check is a safety net, not the business decision, because it only sees the posted balance, not holds. The decline happens in the issuer at authorisation, against available balance (posted minus active holds), and is saved as a declined authorisation that commits normally. If the ledger check ever fires, something upstream is broken (for example a capture larger than its hold), so the whole transaction rolls back. The issuer never catches the ledger's exception to produce a decline.
Trade off: rules are written twice and can drift apart; trigger logic is hidden from someone reading only the Java; changing a rule needs a migration; every posting insert runs extra lookups and a sum at commit (fine at simulator scale).
Proof: 18 schema tests insert bad data with raw SQL, bypassing Java entirely, and the database rejects every case. EntryTest (4 plain unit tests, no database) shows Java rejects a single posting entry, an entry off by one cent, and more than 2 decimal places, and accepts a balanced entry.

### 5. Holds outside the ledger
Problem: when Sam taps his card, the issuer approves and reserves the money, but nothing has moved yet. Sam's available balance must drop straight away so he can't spend the same money twice, while his posted balance (what the bank actually owes him) stays the same until the capture.
Options: holds as pending entries in the ledger; a single held amount column on the account; one row per authorisation in the issuer, where an approved authorisation is the hold.
Choice: one row per authorisation in the issuer. The ledger records only money that has really moved, so reconciliation never has to separate moved money from reserved money. Each hold can be captured, partly captured, released or expire on its own (hold 60, capture 35, release the other 25). A single held amount column can't tell holds apart, so one hold can't be released or captured by itself. Pending ledger entries would need extra entries for every release, expiry or amount change.
Expiry: a hold that is never captured or released must not block Sam's money forever. Options: a background job that marks old holds EXPIRED; store expires_at on the authorisation and treat a hold as inactive once that time has passed, checked whenever it is read; both together. Chosen: both together, with clear roles. The time check decides whether a hold counts, in every money query (available balance, capture, release), written in exactly one place so no query can forget it. A later tidy up job only sets the status to EXPIRED for people and the visualiser; if it fails or runs late, no money is wrong. Only the time check is built in milestone 1; the job waits until the visualiser needs it. Rejected: the job alone, because between the deadline and the next run (or forever, if the job stops) Sam's money stays blocked. The window is a fixed setting (7 days by default) so scenarios can shorten it.
Trade off: available balance (posted minus active holds) now comes from two tables in two modules, so the database triggers can't protect it. The rule lives only in the issuer's Java, and the check must read both tables in one SERIALIZABLE transaction (the reason for decision 6). A capture must mark the hold captured and post the ledger entry in the same transaction; otherwise the money is counted twice (still held and also posted) or not at all. The status column alone can be misleading (APPROVED for a hold that has already expired) until the tidy up job exists.
Proof (planned): issuer double spend test: posted 300, an active hold of 100, two holds of 150 at once, exactly one approved. A full capture leaves available balance unchanged (the hold drops out and the posting comes in). A partial capture releases the rest. A hold whose expires_at is already in the past does not reduce available balance, and a capture against it is refused.

### 6. Concurrency control for balance checks (headline decision)
Problem: two operations taking money from the same account at the same moment both read the old balance, so both pass the check and the account overspends (two 150 withdrawals against 200 leave minus 100).
Options: row lock with SELECT FOR UPDATE (the second operation waits); optimistic locking with a version column (nothing waits; a version mismatch at write time means retry; fastest when clashes are rare); SERIALIZABLE isolation (nothing waits; Postgres cancels one transaction at commit with SQL state 40001 and the code retries it).
Choice: SERIALIZABLE. Available balance comes from two tables (ledger postings and active holds in the authorisation table). With row locks, every path touching either table must remember to take the right lock, and a forgotten lock silently brings the race back. SERIALIZABLE detects the clash whether or not anyone remembered. It also adds no columns, and with an insert only ledger, deadlocks become very unlikely.
Retry design:
* Where: the retry loop sits outside the transaction, so every attempt gets a fresh one. After 40001 Postgres treats the transaction as dead and rejects every further statement. With SERIALIZABLE the error often arrives at commit, which in Spring happens after the method returns, so a retry inside the method would never even see it. The wrapper refuses to start if a transaction is already active. Watch for calls inside the same class skipping Spring's transaction wrapper.
* What: retry only SQL states 40001 (serialization failure) and 40P01 (deadlock), checked on the SQLException itself, not on Spring's exception class names. Never retry business outcomes (insufficient funds is a decline) or bugs (trigger failures). A duplicate cause means already posted, so treat it as done.
* How often: up to 5 attempts, with waits of 10, 20, 40 and 80 ms plus up to 10 ms of random jitter, so two colliding requests don't line up again. The wait gives the other transaction time to finish before the next attempt starts. Worst case is about 200 ms of waiting, well inside a card authorisation timeout.
* When it gives up: throw RetriesExhaustedException; the issuer declines with a system error reason. Never hang or fail silently.
* Scope: the retried block does database work only. Messages are sent after commit, because a rollback cannot take back a sent message. Everything the operation reads (balances, the authorisation row) is read inside the retried block, so each attempt decides on fresh data, not on what the cancelled attempt saw.
* Enforcement: MANDATORY on post() only checks that a transaction exists, not its isolation level. A caller with plain @Transactional runs READ COMMITTED and the race comes back silently, the same weakness used against row locks. Chosen: enforce in Java. Every code path that checks a balance asks Postgres for the current isolation level and refuses unless it is SERIALIZABLE. Rejected: making SERIALIZABLE the database default, because every transaction everywhere would then need retry logic.
  Trade off: every money transaction must run SERIALIZABLE and go through the retry wrapper; busy accounts cause repeated cancellations; Postgres sometimes cancels transactions that would not really have conflicted (reads are tracked coarsely and the check is cautious), so retries happen even under light load; transactions must stay short, because long ones are more likely to be cancelled after doing their work. The caller's timeout (later, on the message bus) must be longer than the worst case retry time, otherwise the caller gives up and resends while the issuer is still retrying. Indexes on ledger_posting(account_id) and (entry_id) exist and are used, but Postgres tracks reads by page, not by exact row, so accounts whose rows share a page still cancel each other (measured below).
  Safety: a retry after 40001 is safe on its own, because nothing was committed. Idempotency covers a different case: the first attempt did commit, but the caller never heard back (lost reply, connection dropped during commit). That is entry 8.
  Why I knew this: in MARS, two requests inserted the same ticker row at once; the losing insert hit a unique constraint, the failure stayed in the session, and the retry crashed on it. Fixed by moving the upsert into its own transaction, so a conflict only rolled back that insert. Alternative fix to be ready to discuss: INSERT ON CONFLICT, which avoids the exception entirely.
  Proof (measured 15 Dec, LedgerConcurrencyTest and SerializableTxTest):
* Double spend: two threads forced to read the balance before either writes (a latch to start together, a barrier after the read), each taking 150 from 200. 100 of 100 runs: exactly one capture posted, the other refused after exactly 1 retry, balance 50.
* Without protection: the same race at READ COMMITTED overspent in 20 of 20 runs (balance minus 100).
* Enforcement: post() inside a READ COMMITTED transaction is refused and writes nothing.
* False cancellations: two different accounts at once needed a retry in 100 of 100 runs, even with the index used. Both still succeeded every time.
* Retry rules: gives up after exactly 5 attempts; retries a deadlock (40P01) and then succeeds; never retries insufficient funds (called once); refuses to run inside another transaction.

### 8. Idempotency (headline decision)
Ledger half, built in milestone 1. Request keys come in milestone 2.
Problem: the same cause (for example one capture) must never be posted twice, because a second entry would move the money twice. Duplicates arrive through retries, duplicate messages or two requests at once.
Options: check in Java first, then insert (two requests can both check, both find nothing and both insert); a unique constraint on (bank, cause_kind, cause_id) and catch the unique violation (the error aborts the whole transaction, the same bug I hit in MARS); a unique constraint with INSERT ON CONFLICT DO NOTHING RETURNING id (no error; no row back means already posted, so return the existing ID).
Choice: unique constraint with ON CONFLICT DO NOTHING. The constraint detects the duplicate whatever code path wrote it, in any isolation level, and the transaction stays usable. The entry is inserted before the balance check, because a retry of something already posted must still succeed even if the balance has dropped since.
Trade off: the duplicate path returns the existing ID without checking the new entry matches the old one (open question). Under SERIALIZABLE, a concurrent duplicate comes back as 40001 instead of no row, so this depends on the retry wrapper. It only protects ledger entries: holds are not ledger entries, so a retried authorisation can still create a second hold until request keys exist in milestone 2.
Proof (measured 15 Dec):
* In a row: posting the same cause twice returns the same entry ID and the balance is not doubled; a retry of a posted capture still succeeds after the balance dropped to 0 (LedgerServiceTest).
* At once: two threads posting the same cause together, 100 of 100 runs: one entry, both callers got the same ID, and every run went through the 40001 and retry path (LedgerConcurrencyTest).

## Open questions from mini mocks
- Corrections and cause uniqueness: a wrong capture (CAPTURE, 7) can be reversed, but the correct capture can't reuse CAPTURE, 7 because each cause is posted once. Decide later: a single adjustment entry for the difference, or a full reversal plus a correction cause. Not needed for the early January core.
- Gap found while proving the posting trigger: a later transaction can still add a balanced pair of postings (+10 and minus 10) to an entry committed earlier. Append only blocks UPDATE and DELETE, not new lines on old entries. Options: a trigger that only allows postings in the same transaction as their entry; or rely on LedgerService always writing an entry and its postings together. Decide at the end of milestone 1; mention it as a known gap in entry 3.
- Prevention belongs in the issuer, not the ledger: a capture must never exceed the authorised (held) amount. Log it with the payment state machine entry (9).
- Duplicate cause with different content: post() returns the existing ID without checking the new entry matches (same total, same accounts). A bug posting different money under the same cause would go unnoticed. Out of scope for the core; mention as a known gap in entry 8.
- When I would switch away from SERIALIZABLE (mini mock, 16 Dec): be ready to say at what point false cancellations become too costly, and what I would move to (lock the account row as the one entry point for every money path, or a cached balance on the account row updated under that lock). Not built; an answer to have ready.
- Confirm why different accounts clash (optional, after milestone 1): inspect SIRead locks in pg_locks during a test transaction, or create many filler accounts between the two test accounts and rerun the different accounts test. Until then, say the page explanation is the likely cause, not a proven one.

## Defaults (not logged)
Java 25, Maven, YAML config, Postgres 18 in Docker Compose, Flyway migrations, Testcontainers (real Postgres in tests, because the rules live in Postgres triggers), runs locally, AUD only, ledger_ table prefixes, lookup tables for fixed lists, bank codes and fictional bank names, environment variables for local credentials, JdbcClient for SQL.