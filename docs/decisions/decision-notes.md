# Decision Notes: Payments Simulator

Rough notes written while building. At the end of each milestone they get polished into final log entries (Problem, Options, Choice, Trade off, Proof). Target: about 10 logged decisions for the whole project.

## Planned entries

| # | Entry | Status |
|---|---|---|
| 1 | Ledger design: double entry with calculated balances (headline decision) | Rough note done |
| 2 | How money is stored | Rough note done; V3 migration done |
| 3 | Audit trail | Rough note done |
| 4 | Where rules are enforced | Rough note done |
| 5 | Holds outside the ledger | To write |
| 6 | Concurrency control for balance checks (headline decision) | Rough note done: SERIALIZABLE chosen |
| 7 | Architecture: modular monolith and in process message bus | To write |
| 8 | Idempotency (headline decision) | Ledger half built; request keys in milestone 2 |
| 9 | Payment status as a state machine | Milestone 1 |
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
Trade off: rules are written twice and can drift apart; trigger logic is hidden from someone reading only the Java; changing a rule needs a migration; every posting insert runs extra lookups and a sum at commit (fine at simulator scale).
Proof: 18 schema tests insert bad data with raw SQL, bypassing Java entirely, and the database rejects every case. EntryTest (4 plain unit tests, no database) shows Java rejects a single posting entry, an entry off by one cent, and more than 2 decimal places, and accepts a balanced entry.

### 6. Concurrency control for balance checks (headline decision)
Problem: two operations taking money from the same account at the same moment both read the old balance, so both pass the check and the account overspends (two 150 withdrawals against 200 leave minus 100).
Options: row lock with SELECT FOR UPDATE (the second operation waits); optimistic locking with a version column (nothing waits; a version mismatch at write time means retry; fastest when clashes are rare); SERIALIZABLE isolation (nothing waits; Postgres cancels one transaction at commit with SQL state 40001 and the code retries it).
Choice: SERIALIZABLE. Available balance comes from two tables (ledger postings and active holds in the authorisation table). With row locks, every path touching either table must remember to take the right lock, and a forgotten lock silently brings the race back. SERIALIZABLE detects the clash whether or not anyone remembered. It also adds no columns, and with an insert only ledger, deadlocks become very unlikely.
Trade off: every money transaction must run SERIALIZABLE; every caller needs retry logic, limited (for example 3 attempts with a short pause) and safe to repeat (relies on idempotency); the retry wraps the whole business operation, not just the ledger insert; busy accounts cause repeated cancellations; Postgres sometimes cancels transactions that would not really have conflicted (reads are tracked coarsely and the check is cautious), so retries happen even under light load; transactions must stay short, because long ones are more likely to be cancelled after doing their work.
Proof: concurrency test with two committing threads released together by a latch, each taking 150 from 200: exactly one succeeds, the other is cancelled, retried and rejected, and the balance ends at 50, over 100 runs. Run the same test at the default isolation level (READ COMMITTED) to count how many runs overspend without protection.

## Open questions from mini mocks
- Corrections and cause uniqueness: a wrong capture (CAPTURE, 7) can be reversed, but the correct capture can't reuse CAPTURE, 7 because each cause is posted once. Decide later: a single adjustment entry for the difference, or a full reversal plus a correction cause. Not needed for the early January core.
- Gap found while proving the posting trigger: a later transaction can still add a balanced pair of postings (+10 and minus 10) to an entry committed earlier. Append only blocks UPDATE and DELETE, not new lines on old entries. Options: a trigger that only allows postings in the same transaction as their entry; or rely on LedgerService always writing an entry and its postings together. Decide at the end of milestone 1; mention it as a known gap in entry 3.
- Prevention belongs in the issuer, not the ledger: a capture must never exceed the authorised (held) amount. Log it with the payment state machine entry (9).

## Defaults (not logged)
Java 25, Maven, YAML config, Postgres 18 in Docker Compose, Flyway migrations, Testcontainers (real Postgres in tests, because the rules live in Postgres triggers), runs locally, AUD only, ledger_ table prefixes, lookup tables for fixed lists, bank codes and fictional bank names, environment variables for local credentials, JdbcClient for SQL.