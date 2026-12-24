# Decision Notes: Payments Simulator

Rough notes I write while building. At the end of each milestone I polish them into final entries (Problem, Options, Choice, Trade off, Proof). Target: about 10 decisions for the whole project.

## Status

| # | Decision | Status |
|---|---|---|
| 1 | Ledger design (headline) | Rough note done |
| 2 | How money is stored | Rough note done; V3 migration done |
| 3 | Audit trail | Rough note done |
| 4 | Where rules are enforced | Rough note done |
| 5 | Holds outside the ledger | Rough note done; built (V5, authorise, capture, release); proof measured 22 and 24 Dec |
| 6 | Concurrency control for balance checks (headline) | Rough note done; built; proof measured; mini mock done 16 Dec |
| 7 | Architecture: modular monolith and in process message bus | To write |
| 8 | Idempotency (headline) | Ledger half done and measured; request keys in milestone 2 |
| 9 | Authorisation status as a state machine | Rough note done 17 Dec; capture and release built; proof measured 24 Dec |
| 10 | Timeouts, retries and reversals | Milestone 2 |

---

## 1. Ledger design (headline)

**Problem**
I need balances that are always correct and that I can explain.

**Options**
1. A balance column on each account
2. A balance column plus a transaction log
3. A double entry ledger, with balances calculated from postings

**Choice: double entry**
Every entry's lines sum to zero, so money can't be created or lost, and the database enforces that. Balances are calculated from the postings, so they can't drift away from the history, and I can work out what a balance was at any point in the past.

**Trade off**
More rows and more complex writes. Adding up postings also gets slower as history grows. The usual fix, if I ever need it, is a cached balance on the account that gets checked against the sum.

**Proof**
- 18 schema tests pass against real Postgres (Testcontainers), covering balanced, single posting, empty and unbalanced entries.
- Sam's postings sum to minus 150 and show to him as 150.

---

## 2. How money is stored

**Problem**
Money has to be exact. Fractions of a cent should never appear or disappear because something rounded them quietly.

**Options**
1. NUMERIC(19,2)
2. NUMERIC(19,4) with a check that every amount is whole cents
3. BIGINT cents

**Choice: NUMERIC(19,2)**
AUD has 2 decimal places, and this saves converting by 100 everywhere. The catch is that Postgres silently rounds extra decimals on insert, so Java rejects any amount with more than 2 decimal places (setScale with UNNECESSARY) before it gets there. HALF_EVEN rounding is only used when calculating fees.

**Trade off**
The database can't catch extra decimals by itself, so this relies on every write going through LedgerService, and through Amounts.requireValid for deposits, authorisations and captures.

**Proof**
- databaseRoundsExtraDecimals shows Postgres turning 50.005 into 50.01 without complaining.
- EntryTest.postingRejectsMoreThanTwoDecimalPlaces shows Java rejecting 10.499 before it reaches the database.
- IssuerServiceTest rejects a deposit of 200.001 and leaves the balance unchanged.

---

## 3. Audit trail

**Problem**
The money history has to work as evidence. It needs to be complete, explain what happened, when and why, and be impossible to change quietly.

**Options**
1. Allow edits and keep no history
2. Allow edits and copy old values into a history table
3. Append only tables, where corrections are reversing entries

**Choice: append only**
Database triggers block any change to ledger_entry and ledger_posting. Because the ledger is the history, the two can never disagree, and a correction shows up as a visible reversing entry. Every entry records when it happened (created_at) and why (cause_kind and cause_id).

**Trade off**
There are no quick fixes: a correction needs a reversing entry plus the correct one. The data grows forever, nothing records who made a change, and a database superuser could still turn the triggers off. On the plus side, the ledger holds no personal details, so deletion requests don't clash with it.

**Proof**
- Schema tests show UPDATE and DELETE are rejected on ledger_posting, UPDATE on ledger_entry, and TRUNCATE on ledger_posting (part of the 18).
- Later: a reversal test where the balance goes back to where it started and both entries are still there.

---

## 4. Where rules are enforced

**Problem**
The money rules (balanced entries, one bank's books per entry, matching currency, append only, whole cents) have to hold no matter what writes the data.

**Options**
1. Database only, with constraints and triggers
2. Java only
3. Both

**Choice: both**
The database is the last line of defence. It still holds if data comes in through manual SQL, a future module that skips LedgerService, or a bug. Java checks first, so errors show up earlier and are easier to read. A couple of rules can only live in Java: rejecting extra decimals, and checking available balance against holds. The frontend only gives friendly feedback, and I never rely on it because anyone can get around it.

**Insufficient funds**
The real decline happens in the issuer at authorisation, against available balance (posted minus active holds). It's saved as a declined authorisation and commits normally. The ledger's own balance check is a safety net that only sees the posted balance. If it ever fires, something upstream is broken (like a capture bigger than its hold), so the whole transaction rolls back. The issuer never catches that exception to turn it into a decline.

**Trade off**
Rules are written twice and can drift apart. Someone reading only the Java won't see the trigger logic. Changing a rule needs a migration. Every posting insert also runs extra lookups and a sum at commit, which is fine at simulator scale. The rules also can't tell if money went to the wrong account: my first capture credited cash when it should have credited payable to network, the entry still summed to zero, and the database accepted it. Only a test that checks each account catches that.

**Proof**
- 18 schema tests insert bad data with raw SQL, skipping Java completely, and the database rejects every one.
- EntryTest (4 unit tests, no database) shows Java rejecting a single posting entry, an entry off by one cent and more than 2 decimal places, and accepting a balanced entry.
- IssuerServiceTest: a tap of 150 against 100 is saved as a DECLINED row with reason INSUFFICIENT_FUNDS and no deadline, and nothing is held.

---

## 5. Holds outside the ledger

**Problem**
When Sam taps his card, the issuer approves the payment and reserves the money, but nothing has actually moved yet. His available balance needs to drop straight away so he can't spend the same money twice. His posted balance, which is what the bank really owes him, stays the same until the capture.

**Options**
1. Holds as pending entries in the ledger
2. One held amount column on the account
3. One row per authorisation in the issuer, where an approved authorisation is the hold

**Choice: one row per authorisation**
The ledger only records money that has really moved, so reconciliation never has to separate moved money from reserved money. Each hold can be captured, partly captured, released or expire on its own, for example hold 60, capture 35, release the other 25. A single held amount column can't tell holds apart, so I couldn't release or capture one hold by itself. Pending ledger entries would need an extra entry for every release, expiry or amount change.

**Expiry**
A hold that never gets captured or released can't block Sam's money forever, so each hold gets an expires_at. The window is 7 days by default and is a setting, so scenarios can shorten it.

Options:
1. A background job that marks old holds EXPIRED
2. Check expires_at whenever a hold is read
3. Both

I chose both, with each doing a different job. The time check is what decides the money, and every money query (available balance, capture, release) uses it. A tidy up job can come later to set the status to EXPIRED so people and the visualiser can read it. If that job runs late or breaks, no money is wrong, so I'll only build it when the visualiser needs it. The job on its own isn't enough: between the deadline and its next run, or forever if it stops, Sam's money stays blocked.

**One definition of an active hold (built: issuer_active_hold in V5)**
The time rule needs to live in one place so no query forgets it. It's a view, defined as status = 'APPROVED' AND expires_at > now(). A view is just a saved query: it stores nothing and runs fresh every time it's read, so it's always current. The deadline is set by the database clock (now() plus the window), the same clock the view compares against.

Every money query reads from the view. Capture and release both update through it too, for example UPDATE issuer_active_hold SET status = 'CAPTURED' WHERE id = ?. Postgres adds the view's filter to the update, so an expired, released or already captured hold matches 0 rows, and 0 rows means refuse.

The view only protects queries that use it. A query that goes to the table directly skips the rule, so the expiry tests are the real safety net. The alternative is a single Java method that holds the condition. It has the same limit and only covers Java code, while the view also covers manual SQL and other modules. A materialised view is the wrong tool here, because it stores its results and goes stale, the same problem as the job on its own. If someone asks what stops people bypassing the view: a database user with no direct access to the table, which is overkill for this project.

**Trade off**
Available balance now comes from two tables in two modules, ledger postings and issuer holds, so the database triggers can't protect it. That rule lives only in the issuer, and the check has to read both tables in one SERIALIZABLE transaction, which is exactly why I chose SERIALIZABLE in decision 6. A capture also has to mark the hold captured and post the ledger entry in the same transaction. If only one happens, the money is either counted twice (still held and also posted) or not at all. Until the tidy up job exists, the status column on its own can be misleading, showing APPROVED on a hold that has already expired. A tap with an unknown card saves nothing, because there's no card for the row to point to, so the issuer keeps no record of those attempts.

**Proof: holds (measured 22 Dec, IssuerServiceTest)**
- Issuer double spend: posted 300, an active hold of 100, and two holds of 150 raced at once with no barrier. In 100 of 100 runs exactly one was approved and the other declined for insufficient funds, holds ended at 250 and the posted balance stayed 300. 99 of the 100 runs needed a retry, so the race really happened almost every time.
- Approved within available: the row is APPROVED with a deadline about 7 days away, nothing moves in the ledger, and the amount shows as held.
- Released and expired holds don't count: posted 300, active holds of 100 and 50, a RELEASED hold of 40 and an APPROVED hold past its deadline of 80. A tap of 160 is declined and a tap of 150 is approved. Each excluded row is excluded by exactly one rule, so the status check and the time check are each proven.
- Unknown card: declined with CARD_NOT_FOUND and no row saved.

**Proof: capture (24 Dec, IssuerServiceTest)**
- Full capture: posted 200, hold 50, capture 50. Posted drops to 150 and held drops to 0, so available stays at 150 before and after. Payable to network goes up by 50 and cash doesn't move, because NAP owes the money but hasn't paid it yet.
- Partial capture: posted 200, hold 60, capture 35. Posted is 165 and held is 0, so the uncaptured 25 frees up in the same transaction with no extra step.
- A capture against a hold past its deadline is refused with HOLD_EXPIRED, even though its status still says APPROVED.

---

## 6. Concurrency control for balance checks (headline)

**Problem**
Two payments hit the same account at the same moment. Both read the old balance, both pass the check, and the account overspends: two 150 withdrawals against 200 leave minus 100.

**Options**
1. Row lock with SELECT FOR UPDATE. The second payment waits for the first.
2. Optimistic locking with a version column. Nothing waits, and a version mismatch at write time means retry. Fastest when clashes are rare.
3. SERIALIZABLE isolation. Reads never wait. Postgres cancels one of the clashing transactions (SQL state 40001) and my code retries it. (Two updates to the same row still queue for a moment, then the second is cancelled.)

**Choice: SERIALIZABLE**
Available balance comes from two tables, ledger postings and active holds, and there's no single row whose lock naturally covers both. With row locks, every path that touches either table has to remember to lock the same row first, and one forgotten lock silently brings the race back. SERIALIZABLE catches the clash whether anyone remembered or not. It also adds no columns, and with an insert only ledger, deadlocks are very unlikely.

**How it works**
My code and Postgres have separate jobs. My code knows the rule: read the total, add this amount, refuse if it's too much. Postgres has no idea that rule exists. It only makes sure the result is the same as if the transactions had run one after the other.

Postgres takes notes on what each transaction reads, including the place in the index where new matching rows would go. It then checks every write against those notes, without reading anything again. If two transactions each write something the other one read, no order of running them one after the other makes sense, so it cancels one with 40001. The retry reads the new total, and my code makes the real decision.

Example: two taps of 150 against 200 available. Both read 200 and both insert a hold. Postgres cancels one, the retry reads 50, and my code declines it.

It never looks at the amounts. Two taps of 10 at the same moment can also clash, even though both fit. One gets retried and then approved. So a cancellation never means "too much money", it means "what you read has changed, check again".

**When a conditional update is enough**
It depends on what the rule is about. If it's about one row (is this hold still APPROVED?), both requests fight over that row and a conditional update handles it (decision 9). If it's about a total across many rows (do the holds fit the balance?), each request inserts its own new row and there's nothing shared to fight over, so I need SERIALIZABLE.

**Retry design**
- **Where:** the retry loop sits outside the transaction, so every attempt gets a fresh one. After a 40001, Postgres treats the transaction as dead. The error often arrives at commit, which in Spring happens after the method has returned, so a retry inside the method would never even see it. The wrapper refuses to start if a transaction is already open.
- **What:** only SQL states 40001 (serialization failure) and 40P01 (deadlock), checked on the SQLException itself. Business outcomes like insufficient funds and bugs like trigger failures are never retried. A duplicate cause means it was already posted, so it counts as done.
- **How often:** up to 5 attempts, waiting 10, 20, 40 and 80 ms plus up to 10 ms of random jitter, so two clashing payments don't line up again. The wait gives the other transaction time to finish. The worst case is about 200 ms, well inside a card authorisation timeout.
- **Giving up:** throw RetriesExhaustedException, so it never hangs or fails silently. authorise catches it around the whole tx.run call, because it's thrown after the last attempt has ended, and a catch inside the block could swallow the 40001 and stop the retry. It logs the failure and answers DECLINED with reason SYSTEM_ERROR. No row is saved, since every attempt was rolled back, so no money is held and the merchant can safely try again. The cost is that the issuer's tables keep no record of that tap, only the log does.
- **Scope:** the retried block only does database work. Messages go out after commit, because a rollback can't take back a message that's already been sent.
- **Reads go inside the block:** SERIALIZABLE only protects what I read inside the transaction, so the balance has to be read there. First reason, detection: Postgres can't spot a conflict on a read it never saw. If the balance is read before the transaction starts, two taps look like two unrelated inserts and both commit, with no cancellation at all. Second reason, fresh data: a retry has to decide using the new balance, never the one the cancelled attempt saw.
- **Enforcement:** MANDATORY on post() only checks that a transaction exists, and says nothing about its isolation level. A caller using a plain @Transactional would run READ COMMITTED, and the race would come back silently. So every path that checks a balance asks Postgres for the isolation level and refuses unless it's SERIALIZABLE. A forgotten lock fails silently, while a forgotten SERIALIZABLE fails loudly. I rejected making SERIALIZABLE the database default, because then every transaction everywhere would need retry logic.
- **What the guard misses:** it checks the isolation level, so it can't tell if the balance was read outside the transaction. The double spend test is what catches that mistake.

**Trade off**
Every money transaction has to run SERIALIZABLE through the retry wrapper, and busy accounts will see repeated cancellations. Postgres also sometimes cancels transactions that wouldn't really have clashed. It likely tracks reads by page, so accounts whose rows share a page cancel each other, even with the indexes on ledger_posting(account_id) and (entry_id) being used (measured below). Transactions need to stay short, because long ones are more likely to be cancelled after doing their work. Later, the caller's timeout on the message bus has to be longer than the worst case retry time, otherwise the caller gives up and resends while the issuer is still retrying.

**Safety**
A retry after a 40001 is safe on its own, because nothing was committed. Idempotency covers a different case, where the first attempt did commit but the caller never heard back (a lost reply, or the connection dropping during commit). That's decision 8.

**Why I knew this**
In MARS, two requests tried to insert the same ticker row at once. The losing insert hit a unique constraint, the failure stayed in the session, and the retry crashed on it. I fixed it by moving the upsert into its own transaction, so a conflict only rolled back that insert. I should be ready to discuss the alternative fix too: INSERT ON CONFLICT, which avoids the exception entirely.

**Proof (measured 15 Dec and 22 Dec)**
- Double spend in the ledger: two threads forced to read the balance before either writes (a latch to start them together, a barrier after the read), each taking 150 from 200. In 100 of 100 runs, one capture posted and the other was refused after exactly 1 retry, leaving a balance of 50.
- Double spend at the issuer, across both tables: two holds of 150 against 200 available, raced naturally. 100 of 100 runs approved exactly one, and 99 of 100 went through a retry (details in decision 5).
- No protection: the ledger race at READ COMMITTED overspent in 20 of 20 runs, leaving minus 100. I haven't run this comparison on the issuer race.
- Enforcement: post() inside a READ COMMITTED transaction is refused and writes nothing.
- False cancellations: two different accounts at once needed a retry in 100 of 100 runs, with the index in use. Both still succeeded every time.
- Retry rules: gives up after exactly 5 attempts, retries a deadlock (40P01) and then succeeds, never retries insufficient funds (called once), and refuses to run inside another transaction.
- Retries run out (24 Dec): with a mocked wrapper that always gives up, authorise answers DECLINED with SYSTEM_ERROR, returns no id and holds nothing.

**Side experiment (23 Dec, a separate script against the V5 tables, outside my test suite)**
Two overlapping SERIALIZABLE transactions each insert a hold of 150 with 200 available, 50 runs each way:

| Where held funds are read | Cancelled | Total held |
|---|---|---|
| Inside the transaction | 1 in every run | 150 |
| Outside the transaction | 0 in every run | 300 (overspent) |

---

## 8. Idempotency (headline)
The ledger half is built in milestone 1. Request keys come in milestone 2.

**Problem**
The same cause, like one capture, must never be posted twice, because a second entry would move the money twice. Duplicates come from retries, duplicate messages, or two requests arriving at once.

**Options**
1. Check in Java, then insert. Two requests can both check, both find nothing, and both insert.
2. A unique constraint on (bank, cause_kind, cause_id), and catch the unique violation. The error kills the whole transaction, which is the same bug I hit in MARS.
3. A unique constraint with INSERT ON CONFLICT DO NOTHING RETURNING id. There's no error. If no row comes back, it was already posted, so I return the existing ID.

**Choice: option 3**
The constraint catches the duplicate whatever code path wrote it, at any isolation level, and the transaction stays usable. I insert the entry before the balance check, so a retry of something already posted still succeeds even if the balance has dropped since.

**Trade off**
The duplicate path returns the existing ID without checking that the new entry matches the old one (see open questions). Under SERIALIZABLE, a duplicate arriving at the same moment comes back as a 40001 error, so this relies on the retry wrapper. It also only protects ledger entries. Holds aren't ledger entries, so a retried authorisation could still create a second hold until request keys exist in milestone 2.

**Proof (measured 15 Dec)**
- In a row: posting the same cause twice returns the same ID, and the balance isn't doubled. A retry of a posted capture still succeeds after the balance has dropped to 0 (LedgerServiceTest).
- At once: two threads posting the same cause together, over 100 of 100 runs, produced one entry, both callers got the same ID, and every run went through the 40001 and retry path (LedgerConcurrencyTest).

---

## 9. Authorisation status as a state machine

**Problem**
Once a hold is approved, later messages try to change it: a capture, a release, a resend of either, or a capture that arrives late. If any message can set any status, the last write wins, and a late or repeated message can undo something money already depends on. For example, a delayed capture arriving after a release would charge Sam for an order he cancelled.

**The states**
A row is born APPROVED or DECLINED, decided once by the issuer. Only APPROVED can move, to CAPTURED, RELEASED or EXPIRED, and everything else is final. So the whole rule is: you can only change a hold that is still APPROVED. Picture in diagrams.md, section 3.

**Partial capture**
Options: a separate partly captured status, or CAPTURED with a captured_amount where the rest counts as released.
I chose CAPTURED with a captured_amount. The status says where the hold is in its life, and the amounts say how much. Putting amounts into statuses breaks down quickly. The cost is that a hold can only be captured once, so split shipments (several captures against one hold) aren't supported, which is fine for the core.

**Options for stopping illegal moves**
1. A Java check: read the status, then update if the move is allowed
2. A trigger that raises an exception on any change to a row that's no longer APPROVED
3. A conditional update: UPDATE ... WHERE id = ? AND status = 'APPROVED', written through the active hold view from decision 5

**Choice: the conditional update**
The check and the change happen in one statement. An illegal move simply matches 0 rows, with no error, so the transaction stays healthy. That means I can return a clear refusal and, in milestone 2, store that response under the idempotency key, so a resend of the same request gets the stored answer straight away.

A trigger reaches the same money outcome, but it refuses by raising an exception, which kills the whole transaction. Everything in it rolls back, including the idempotency key, so nothing about the refusal is stored and every resend runs the whole thing again. A Java check needs a separate read and write. SERIALIZABLE would still catch two requests racing, but that's two steps and a retry where one statement does the job.

The main reason is consistent answers to resends. Performance is a small bonus.

**A capture bigger than its hold**
The same update handles this with one more condition, amount >= the captured amount, so it's also just 0 rows. CHECK (captured_amount <= amount) in V5 stays as the backstop, because it refuses with an exception.

**What a refusal is**
It's only the answer sent back to the merchant. Nothing is posted and the hold isn't changed. There are two separate lists: AuthorisationStatus is the state of the hold, and HoldOutcome is what I tell the merchant. Capture and release share the same outcomes. When the update matches 0 rows, the code reads the row and translates one into the other. The reason matters: ALREADY_RELEASED means no money moved, while ALREADY_CAPTURED means it did, so a merchant should never treat that one as a failed payment. Refusals aren't stored anywhere until idempotency keys exist in milestone 2.

**Trade off**
Every status change has to be written with the condition. If someone writes an update without it, the database won't stop them, so tests are the safety net. A trigger could be added later purely as a backstop for that kind of bug. The code also has to treat 0 rows as a normal answer and then work out why, by reading the row.

**Proof: capture (24 Dec, IssuerServiceTest)**
In every refusal below, Sam's balance, payable to network and cash are unchanged by the refused capture.

| Capture attempt | Answer |
|---|---|
| Same capture sent twice, one after the other | SUCCESS, then ALREADY_CAPTURED. Sam is charged 50 once |
| 60 on a hold of 50 | EXCEEDS_HOLD. The hold stays active, and capturing 50 afterwards succeeds |
| On a released hold | ALREADY_RELEASED |
| On an APPROVED hold past its deadline | HOLD_EXPIRED |
| On a declined authorisation | NOT_APPROVED |
| On an id that doesn't exist | NOT_FOUND |

**Proof: release (24 Dec, IssuerServiceTest)**
- Release a hold of 50 on a posted balance of 200: SUCCESS, held drops to 0, and nothing moves in the ledger.
- Release after a capture: ALREADY_CAPTURED, and Sam still pays the 50 once.
- Release twice: SUCCESS, then ALREADY_RELEASED.

**Proof: capture against release (24 Dec, IssuerServiceTest)**
A capture and a release of the same hold raced 100 times. Exactly one won every time: capture 57, release 43. The balance matched the winner in every run (150 if captured, 200 if released) and held always ended at 0. 99 of 100 runs needed a retry, so they really overlapped.

What happens in the race: both start with an update to the same row, so whichever gets there first locks it. The other waits, gets cancelled with 40001, retries, sees the hold is no longer active, and refuses with the right reason.

What this proves is the conditional update. It would be safe at READ COMMITTED too: in a side check (a separate script, outside my test suite) the loser simply matched 0 rows there, with no retry. SERIALIZABLE is needed for the balance check in decision 6, where two taps insert different rows and there's no shared row to clash on.

---

## Open questions
- **Corrections and cause uniqueness:** a wrong capture (CAPTURE, 7) can be reversed, but the correct capture can't reuse CAPTURE, 7 because each cause is posted once. The options are one adjustment entry for the difference, or a full reversal plus a correction cause. Not needed for the January core.
- **New postings on old entries:** a later transaction can still add a balanced pair (+10 and minus 10) to an entry committed earlier. Append only blocks UPDATE and DELETE but still allows new lines. Options: a trigger that only allows postings in the same transaction as their entry, or rely on LedgerService always writing an entry and its postings together. Decide at the end of milestone 1, and mention it as a known gap in decision 3.
- **Duplicate cause with different content:** post() returns the existing ID without checking the new entry matches (same total, same accounts), so a bug posting different money under the same cause would go unnoticed. Out of scope for the core; mention it as a known gap in decision 8.
- **When I'd switch away from SERIALIZABLE** (from the 16 Dec mini mock): have an answer ready for when false cancellations cost too much, and what I'd move to, either locking the account row as the one entry point for every money path, or a cached balance on the account row updated under that lock.
- **Why different accounts clash** (optional, after milestone 1): check the SIRead locks in pg_locks during a test transaction, or create lots of filler accounts between the two test accounts and rerun the test. Until then, I call the page explanation the likely cause.
- **Retries running out in capture, release and deposit:** only authorise turns this into an answer. The others still throw, which is loud and safe, because nothing was committed. In milestone 2 the message handler should answer "try again" for captures and releases. It must never look like a final refusal, or the merchant would give up on money it's owed. Settle this with decision 10.
- **Reconciliation** (week of 11 Jan): checks that temporary accounts return to zero, both banks agree on what was paid, and every cause exists. The plan is to report problems and never fix money automatically. It'll probably earn its own decision then.

---

## Defaults (not logged)
Java 25, Maven, YAML config, Postgres 18 in Docker Compose, Flyway migrations, Testcontainers (real Postgres in tests, because the rules live in Postgres triggers), runs locally, AUD only, ledger_ and issuer_ table prefixes, lookup tables for fixed lists, bank codes and fictional bank names, environment variables for local credentials, JdbcClient for SQL.

Each bank's own internal accounts (CASH, PAYABLE_TO_NETWORK) are seeded by a migration (V6), so they exist from the start and code finds them by bank and code.

Foreign keys point from issuer tables to ledger tables, the same direction the code calls in: the issuer uses the ledger, and the ledger knows nothing about the issuer. (The ledger's cause_id has no foreign key for the opposite reason.)

Card numbers are fake and stored as plain text. In production, card data rules (PCI DSS) mean the full number would be stored as a token, with only the last four digits visible. Interview line: "in production this would be a token, and only the last four digits would be visible."

One issuer for now: IssuerService uses a named constant for NAP. If a second issuing bank is added, the bank should be worked out from the account instead.