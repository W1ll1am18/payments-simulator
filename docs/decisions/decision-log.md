# Decision Log: Payments Simulator

A record of the significant design decisions in this project: what was decided, what else was considered, and why.

**Status key:** **Accepted** = decided and in use or about to be built. **Planned** = agreed, not built yet. **Proposed** = suggested, needs my confirmation. **Open** = still to decide.

| # | Decision | Status |
|---|---|---|
| 001 | Card payments first; push-payment scenarios deferred | Accepted |
| 002 | Modular monolith | Accepted |
| 003 | Each party commits its own transactions | Accepted |
| 004 | Custom in-process message bus with failure injection | Planned |
| 005 | Java 25 (LTS), Spring Boot, Maven, YAML config | Accepted |
| 006 | PostgreSQL in Docker Compose, no local install | Accepted |
| 007 | Testcontainers for integration tests | Accepted |
| 008 | Flyway for schema migrations | Accepted |
| 009 | Plain SQL (JdbcClient) for the ledger instead of JPA | Accepted |
| 010 | Dev database credentials from IDE environment variables | Accepted |
| 011 | Double-entry ledger: every entry sums to zero | Accepted |
| 012 | Balances are derived from postings, never stored | Accepted |
| 013 | Ledger is append-only; corrections are reversing entries | Accepted |
| 014 | Sign convention: debit positive, credit negative | Accepted |
| 015 | Account types in a lookup table with normal balance | Accepted |
| 016 | One set of ledger tables for all banks, separated by bank | Accepted |
| 017 | Banks in a lookup table | Accepted |
| 018 | An entry only touches one bank's books | Accepted |
| 019 | Account category, plus a stable code for internal accounts | Accepted |
| 020 | Every entry records its cause; each cause posted once | Accepted |
| 021 | Cause reference has no foreign key | Accepted |
| 022 | Every money-moving event gets its own record | Accepted |
| 023 | Money stored as NUMERIC(19,4), whole cents enforced | Accepted |
| 024 | One currency per entry; AUD only | Accepted |
| 025 | Holds live outside the ledger | Accepted |
| 026 | Lock the account row before checking and posting | Planned |
| 027 | Idempotency keys, inserted first | Planned |
| 028 | Reconciliation checks report, never auto-correct | Planned |
| 029 | Account categories and cause kinds in lookup tables | Accepted |
| 030 | Ledger tables share a `ledger_` prefix | Accepted |
| 031 | Cross-row ledger rules enforced by triggers, and checked again in Java | Accepted |
| 031 | Cross-row ledger rules enforced by triggers, and checked again in Java | Accepted |

---

## Architecture

### 001: Card payments first; push-payment scenarios deferred
**Status:** Accepted
**Context:** The original scenario list mixed card payments (merchant, acquirer, card network, issuer) with bank-to-bank push payments ("scam to a new payee", "payee name mismatch"). Push payments use a different rail (e.g. NPP/PayID, Confirmation of Payee) with no merchant, acquirer or card network.
**Decision:** Build card flows first: hold, capture and settle; hold released; refund; insufficient funds; timeout and retry. Replace "scam to a new payee" with a card-based fraud scenario (card testing: many tiny authorisations in a short time). Push payments are a later addition.
**Alternatives:** Build both rails from the start.
**Consequences:** One coherent flow to build and test first. The bus, ledger, risk engine and idempotency are rail-independent, so push payments can be added later as a small extra flow.

### 002: Modular monolith
**Status:** Accepted
**Context:** The system has several peer parties (merchant, acquirer, card network, issuer) plus shared modules (ledger, risk engine, event log). No single core with plugins.
**Decision:** One Spring Boot application with a package per module. Parties only communicate through the message bus.
**Alternatives:** Layered architecture (no real boundaries between parties); microservices (realistic separation, but heavy to run, deploy and debug for one developer).
**Consequences:** Real module boundaries without distributed-systems overhead. Boundaries can be enforced with Spring Modulith or ArchUnit tests.

### 003: Each party commits its own transactions
**Status:** Accepted
**Context:** In one process it is tempting to wrap several parties' work in one `@Transactional`. Then everything commits or rolls back together, which real banks never do.
**Decision:** Each party owns its tables and commits independently. The bus runs each handler in its own transaction.
**Consequences:** Realistic partial failures become possible (e.g. the issuer approves and commits, but the acquirer times out). This is what makes the timeout, retry and idempotency scenarios meaningful.

### 004: Custom in-process message bus with failure injection
**Status:** Planned
**Context:** Parties need request/reply messaging with timeouts, and a single place to inject faults and capture events for the visualiser.
**Decision:** A small custom `MessageBus`. Messages travel in an `Envelope` (message ID, correlation ID, from, to, body). Handlers run on virtual threads in separate transactions; callers wait with a timeout. A fault plan can inject delay, dropped request, dropped response, duplicate delivery or error, matched deterministically (e.g. "the first response from the issuer"). Every hop is recorded in the event log.
**Alternatives:** Spring `ApplicationEventPublisher` (one-way only, no replies or timeouts, runs in the sender's transaction by default); Kafka or RabbitMQ (an extra system to run, solving problems a single process doesn't have).
**Consequences:** Full control over failure scenarios. Tests are deterministic. About 80 lines of code to own and maintain.

---

## Infrastructure

### 005: Java 25 (LTS), Spring Boot, Maven, YAML config
**Status:** Accepted
**Decision:** Java 25 (latest LTS) with matching language level; latest stable Spring Boot; Maven with the wrapper committed; `application.yaml` instead of `.properties`.
**Why:** An LTS JDK gets long-term updates. Maven has the most Spring examples. YAML reads better for nested settings such as per-party failure injection.
**Note:** The local JDK is Oracle OpenJDK 25.0.2. Oracle's free builds stop receiving updates once the next release ships, so use `eclipse-temurin:25` for Docker images.

### 006: PostgreSQL in Docker Compose, no local install
**Status:** Accepted
**Decision:** Postgres 18 runs from `compose.yaml`. Spring Boot's Docker Compose support starts it with the app and builds the connection details itself (no datasource URL in config). Lifecycle is `start-only`, so the database keeps running between app restarts.
**Alternatives:** Installing PostgreSQL on Windows (conflicts with the container on port 5432; version not pinned in the repo).
**Consequences:** Version pinned in a committed file; anyone can clone and run; easy to reset with `docker compose down`. Mirrors container-based deployment.

### 007: Testcontainers for integration tests
**Status:** Accepted
**Decision:** Each test run starts a throwaway Postgres container, Flyway applies the migrations, tests run, and the container is deleted.
**Consequences:** Tests use a real Postgres (real locking, triggers, constraints), never touch development data, and always start clean.

### 008: Flyway for schema migrations
**Status:** Accepted
**Decision:** All schema changes are numbered SQL files in `src/main/resources/db/migration`. A migration is never edited after it has run; changes go in a new file.
**Consequences:** Schema history is versioned with the code. Flyway's checksum check rejects edited migrations.

### 009: Plain SQL (JdbcClient) for the ledger instead of JPA
**Status:** Accepted
**Context:** The ledger's correctness depends on exactly which rows are locked and when.
**Decision:** Use `JdbcClient` and explicit SQL (e.g. `SELECT ... FOR UPDATE`) for the ledger.
**Alternatives:** JPA with `@Lock(PESSIMISTIC_WRITE)`: same effect, but hides the SQL.
**Consequences:** More code to write, but locking behaviour is visible and easy to explain.

### 010: Dev database credentials from IDE environment variables
**Status:** Accepted
**Context:** `compose.yaml` needs a database username and password.
**Decision:** `compose.yaml` uses `${...}` placeholders. The values are set as environment variables in the IntelliJ run configuration, not committed to the repo and not stored in a `.env` file.
**Alternatives:** Commit the throwaway local credentials (simplest clone-and-run); a git-ignored `.env` file with a committed `.env.example`.
**Consequences:**
- Spring Boot runs `docker compose` as a child process, so the run configuration's environment variables reach Compose.
- Running `docker compose up` from a terminal needs the same variables set in that terminal.
- Anyone cloning the repo must set the variables themselves, so the README must list them.
- Keep the run configuration out of the repo (don't tick "Store as project file" unless the values are removed).
  **Rule:** Real credentials for any deployed environment are never committed; they come from environment variables or a secrets manager.

---

## Ledger design

### 011: Double-entry ledger: every entry sums to zero
**Status:** Accepted
**Context:** Bank balances are debts (the bank owes the customer). Moving money means changing who owes whom, and writing the ledger entry *is* the money moving.
**Decision:** Every journal entry has two or more postings whose amounts sum to zero. Enforced by a deferred constraint trigger, checked at commit so postings can be inserted one at a time.
**Consequences:** Money cannot be created or destroyed by a bug that writes only one side. Combined with "amount is not zero", every entry has at least two postings.

### 012: Balances are derived from postings, never stored
**Status:** Accepted
**Decision:** An account's balance is the sum of its postings. There is no editable balance column.
**Why:** A stored balance can get out of step with the history (e.g. code updates the number, then crashes before writing the record), leaving no way to tell which is right. A derived balance can't disagree with the history, and the balance at any past moment can be calculated.
**Trade-off:** Summing becomes slow at very large volumes. Real systems cache a balance on the account row, update it in the same locked transaction and verify it against the sum. Not needed at simulator scale; revisit if balance queries become slow.

### 013: Ledger is append-only; corrections are reversing entries
**Status:** Accepted
**Decision:** Postings and entries are never updated or deleted (enforced by triggers). Mistakes are fixed by posting a reversing entry (same lines, opposite signs), then the correct entry.
**Consequences:** A complete audit trail: both the mistake and the fix stay visible.

### 014: Sign convention: debit positive, credit negative
**Status:** Accepted
**Decision:** Postings store debits as positive and credits as negative, so "debits equal credits" is the same as "sums to zero". For credit-normal accounts (liabilities, equity, revenue) the sign is flipped for display.
**Example:** Sam deposits $200 (Sam's account -200, Cash +200), then a $50 payment is captured (Sam's account +50, Payable to network -50). Sam's postings sum to -150, shown to Sam as $150.

### 015: Account types in a lookup table with normal balance
**Status:** Accepted
**Decision:** An `account_type` table holds ASSET, LIABILITY, EQUITY, REVENUE and EXPENSE, each with its normal balance (DEBIT or CREDIT). `ledger_account.type` is a foreign key to it. Inserted as reference data in the migration.
**Alternatives:** `TEXT` plus `CHECK` (simpler); Postgres `ENUM` (awkward to change).
**Why:** Consistency and robustness. The normal balance tells code which way to flip the sign and which way "can't go negative" points.

### 016: One set of ledger tables for all banks, separated by bank
**Status:** Accepted
**Context:** In reality each bank keeps its own books in its own systems. In the simulator all banks run in one app and one database.
**Decision:** All banks share the `ledger_account`, `ledger_entry` and `ledger_posting` tables. Every account and entry is labelled with the bank whose books it belongs to.
**Alternatives:** A Postgres schema per bank (`issuer.ledger_posting`, `acquirer.ledger_posting`): more realistic isolation, but duplicated tables and harder cross-bank queries such as reconciliation.
**Framing:** This models one company's central ledger service being used to simulate several banks' separate books.

### 017: Banks in a lookup table
**Status:** Accepted
**Decision:** A `bank` table with a short code as primary key (e.g. `HARBOUR`, `LANEWAY`) and a display name. `ledger_account.bank` and `ledger_entry.bank` are foreign keys to it. Banks use fictional names.
**Why:** Prevents "Harbour Bank" and "harbour bank" being treated as two different banks.

### 018: An entry only touches one bank's books
**Status:** Accepted
**Decision:** Every posting's account must belong to the same bank as its journal entry (enforced by trigger). One card payment therefore produces separate entries in the issuer's and acquirer's books, linked through the card network and settlement.
**Why:** Shared tables mean nothing physical stops code writing a single entry that moves money straight from Sam's account to Bean Co's account. It would sum to zero but skip the network and settlement entirely.

### 019: Account category, plus a stable code for internal accounts
**Status:** Accepted
**Decision:** `ledger_account.category` is CUSTOMER, MERCHANT or INTERNAL. Internal (bank-owned) accounts also have a stable `code` (e.g. `CASH`, `PAYABLE_TO_NETWORK`) with `UNIQUE (bank, code)`, mirrored by a Java enum. `CHECK ((category = 'INTERNAL') = (code IS NOT NULL))`.
**Why:** Code finds internal accounts by bank and code, never by row ID (which depends on creation order). A shared `CUSTOMER` code would break the uniqueness rule, so ownership type is a separate column. `NULL` in `code` has exactly one meaning: "not an internal account".

### 020: Every entry records its cause; each cause posted once
**Status:** Accepted
**Decision:** `ledger_entry` has `cause_kind` (fixed list: DEPOSIT, CAPTURE, REFUND, SETTLEMENT, REVERSAL) and `cause_id` (the event's ID in its own table), with `UNIQUE (bank, cause_kind, cause_id)`.
**Why:** Traceability (answering "what's this $50?" by following the entry to its capture and the capture to the purchase), duplicate prevention (a second post of the same event is rejected and treated as "already posted"), reconciliation and auditing. The kind is needed because IDs from different tables collide; the bank is needed because each bank's IDs come from its own tables.

### 021: Cause reference has no foreign key
**Status:** Accepted
**Context:** `cause_id` points to different tables depending on the kind, so a normal foreign key can't be used.
**Decision:** Keep (kind, id) without a foreign key. Compensate by: posting the entry in the same transaction that creates or updates the cause; passing a typed cause (e.g. `Cause.capture(captureId)`) instead of loose numbers; a reconciliation check that every cause exists.
**Alternatives:** Separate nullable foreign-key columns per cause kind with an "exactly one is set" check: database-enforced, but couples the ledger to every module's tables.
**Why:** Keeps the ledger independent of other modules, following the all-or-nothing principle through shared transactions. Mirrors real systems, where the ledger and card platform are often separate systems and rely on idempotent APIs plus reconciliation.

### 022: Every money-moving event gets its own record
**Status:** Accepted
**Decision:** Each event that moves money has its own record and ID: deposits, captures, refunds, settlement batches. If something can happen more than once for one payment (split captures, partial refunds), each occurrence gets its own record.
**Consequences:** Deposits need a small `deposit` table. Even scenario setup ("give Sam $200") goes through the ledger and its rules.

### 023: Money stored as NUMERIC(19,4), whole cents enforced
**Status:** Accepted
**Decision:**
- `ledger_posting.amount` is `NUMERIC(19,4)`, displayed to 2 decimal places.
- `CHECK (amount = round(amount, 2))`, so every AUD posting is a whole number of cents.
- Currency-conversion and fee maths happen in Java `BigDecimal` at higher precision, then round once, at a single documented point, before posting.
- Rounding rule: `RoundingMode.HALF_EVEN` (banker's rounding), which avoids the upward bias of always rounding halves up across many transactions.
  **Why:** Avoids converting between cents and dollars everywhere, with headroom for conversion maths.
  **Caveat handled:** Postgres silently rounds values beyond the column's scale instead of rejecting them. Without the check, fractions of a cent could build up in balances that can never actually be paid out.
  **Alternative:** `BIGINT` cents (no rounding questions; integer maths; `long` in Java).

### 024: One currency per entry; AUD only
**Status:** Accepted
**Decision:** Currency is stored on both accounts and postings; a posting's currency must match its account's. All postings in an entry share one currency. The simulator uses AUD only.
**Why:** Amounts are unambiguous; the database can enforce matching currencies; retrofitting currency into an append-only table later would be painful. Currency conversion, if added, is a separate pair of entries through a foreign-exchange account.

---

## Payments behaviour

### 025: Holds live outside the ledger
**Status:** Accepted
**Context:** An authorisation hold reduces a cardholder's available balance, but no money has moved and the bank's debt to the customer hasn't changed. Holds are often released, expire, or are captured for a different amount (hotels, fuel, split shipments).
**Decision:** A hold is an `authorisation` row with status `APPROVED`. Available balance = posted balance (from the ledger) minus active holds. Only captures, settlements, refunds and similar events create ledger entries.
**Alternatives:** Holds as "pending" ledger entries: available balance from one place and the same database rules, but the ledger mixes what happened with what might happen, and every release, expiry or amount change needs another entry (with a background job writing reversals for expiries).
**Consequences:** The ledger records only real money movement. Holds and postings must be protected by the same account lock (026).

### 026: Lock the account row before checking and posting
**Status:** Planned
**Context:** Two payments arriving at once can both read the same balance and both succeed (double spend, or lost update).
**Decision:** Lock the account row with `SELECT ... FOR UPDATE`, then check available balance, then post or record the hold, all in one transaction. Holds and captures take the same lock.
**Alternative:** `SERIALIZABLE` isolation (no explicit locks, but conflicting transactions fail and must be retried).
**Test:** A deliberate race (two $150 payments against $200) must result in exactly one approval.

### 027: Idempotency keys, inserted first
**Status:** Planned
**Context:** Retries after timeouts, double-clicks and duplicate deliveries mean the same request can arrive more than once.
**Decision:** Each receiving party stores `(party, key, request_hash, response)`. The key row is inserted first (`INSERT ... ON CONFLICT DO NOTHING`) in the same transaction as the work, so a concurrent duplicate waits on the unique key and then returns the stored response. The same key with a different request is rejected. Operations state the end state where possible ("mark #7 captured") so they are naturally safe to repeat.
**Consequences:** A retried authorisation never creates a second hold. Ledger-level cause uniqueness (020) is a second line of defence.

### 028: Reconciliation checks report, never auto-correct
**Status:** Planned
**Decision:** After settlement and at the end of every scenario, check that temporary accounts (Payable to network, Receivable from network) are back at zero, that both banks' records of the same debt match, that all postings sum to zero, and that every entry's cause exists. Mismatches are reported (log, alert, visualiser flag), never fixed automatically.
**Why:** Fixing money must be a deliberate, traceable act; an automatic fix could hide the real bug. Scenarios with deliberately dropped settlement messages should be flagged, which proves the checks work.

### 029: Account categories and cause kinds in lookup tables
**Status:** Accepted
**Decision:** `account_category` (CUSTOMER, MERCHANT, INTERNAL) and `cause_kind` (DEPOSIT, CAPTURE, REFUND, SETTLEMENT, REVERSAL) are lookup tables with a code as primary key and a description. `ledger_account.category` and `ledger_entry.cause_kind` are foreign keys to them. Reference rows are inserted in migrations.
**Alternatives:** `TEXT` plus `CHECK (... IN (...))`, which is simpler but keeps the allowed values inside a constraint definition.
**Why:** Consistency with `account_type` (015) and `bank` (017): every fixed list in the schema works the same way. The database rejects any value not in the list, and adding a new kind (e.g. CHARGEBACK) is a single `INSERT` in a new migration instead of altering a constraint.

### 030: Ledger tables share a `ledger_` prefix
**Status:** Accepted
**Decision:** The three ledger tables are `ledger_account`, `ledger_entry` and `ledger_posting`.
**Alternatives:** `account`, `entry` and `ledger`. Rejected because `account` clashes with the issuer's and acquirer's own idea of an account in a shared database, and naming the lines table `ledger` would make "the ledger" mean both the whole system and one table.
**Why:** One consistent pattern that shows which module owns each table, keeps the standard accounting terms (account, entry, posting), and groups the tables together in database tools.

### 031: Cross-row ledger rules enforced by triggers, and checked again in Java
**Status:** Accepted
**Context:** Three rules can't be expressed as simple single-column constraints: each entry sums to zero (011), every posting is in its entry's bank (018), and every posting's currency matches its account's (024).
**Decision:**
- **Database (V2 migration):** a deferred constraint trigger for zero-sum (checked at commit); row-level `BEFORE INSERT` triggers for bank match and currency match; `BEFORE UPDATE OR DELETE` and `BEFORE TRUNCATE` triggers making `ledger_entry` and `ledger_posting` append-only (013).
- **Java (`LedgerService`):** the same checks run before anything is inserted, and an `Entry` object can't be constructed unless its lines balance.
  **Alternatives:** Composite foreign keys for currency match (`(account_id, currency)` referencing `ledger_account (id, currency)`) and bank match (a `bank` column on `ledger_posting` with composite keys to both entry and account). Simpler and visible in the table definition, but adds a repeated `bank` column, and zero-sum still needs a trigger.
  **Why:** One consistent mechanism for all cross-row rules. The database is the guarantee whatever writes to it (code, future modules, manual SQL); the Java checks give clear errors earlier. Defence in depth.

---

## Open questions
- Network stand-in processing for issuer timeouts (later, optional).