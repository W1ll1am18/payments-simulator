ALTER TABLE ledger_posting DROP CONSTRAINT posting_amount_whole_cents;
ALTER TABLE ledger_posting ALTER COLUMN amount TYPE NUMERIC(19, 2);