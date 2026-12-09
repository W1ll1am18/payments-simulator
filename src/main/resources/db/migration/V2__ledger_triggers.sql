--Rule: every entry has at least 2 postings, one currency, and its postings sum to zero.
--Checked at COMMIT (deferred), because the postings are inserted one at a time and only balance once all are in.

CREATE FUNCTION assert_entry_balanced(p_entry_id BIGINT) RETURNS void AS $$
DECLARE
    v_count      INT;
    v_currencies INT;
    v_sum        NUMERIC;
BEGIN
SELECT count(*), count(DISTINCT currency), coalesce(sum(amount), 0)
INTO v_count, v_currencies, v_sum
FROM ledger_posting
WHERE entry_id = p_entry_id;

IF v_count < 2 THEN
    RAISE EXCEPTION 'ledger_entry % has % posting(s); at least 2 are required',
        p_entry_id, v_count
        USING ERRCODE = 'check_violation';
END IF;

IF v_currencies > 1 THEN
    RAISE EXCEPTION 'ledger_entry % mixes % currencies; one currency per entry',
        p_entry_id, v_currencies
        USING ERRCODE = 'check_violation';
END IF;

IF v_sum <> 0 THEN
    RAISE EXCEPTION 'ledger_entry % does not balance: postings sum to %',
        p_entry_id, v_sum
        USING ERRCODE = 'check_violation';
END IF;
END;
$$ LANGUAGE plpgsql;

-- Fires when an entry is inserted: catches an entry with no postings at all
CREATE FUNCTION check_entry_balanced_from_entry() RETURNS trigger AS $$
BEGIN
    PERFORM assert_entry_balanced(NEW.id);
RETURN NULL;
END;
$$ LANGUAGE plpgsql;

-- Fires when a posting is inserted: catches one-sided or unbalanced entries
CREATE FUNCTION check_entry_balanced_from_posting() RETURNS trigger AS $$
BEGIN
    PERFORM assert_entry_balanced(NEW.entry_id);
RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER ledger_entry_balanced
    AFTER INSERT ON ledger_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_entry_balanced_from_entry();

CREATE CONSTRAINT TRIGGER ledger_posting_balanced
    AFTER INSERT ON ledger_posting
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_entry_balanced_from_posting();

--Rule: a posting's account must be in the same bank as its entry.
--Checked immediately, before each posting is inserted.

CREATE FUNCTION check_posting_bank_matches_entry() RETURNS trigger AS $$
DECLARE
    v_entry_bank   TEXT;
    v_account_bank TEXT;
BEGIN
SELECT bank INTO v_entry_bank   FROM ledger_entry   WHERE id = NEW.entry_id;
SELECT bank INTO v_account_bank FROM ledger_account WHERE id = NEW.account_id;

-- If the entry or account doesn't exist, let the foreign key report it
IF v_entry_bank IS NULL OR v_account_bank IS NULL THEN
        RETURN NEW;
END IF;

IF v_entry_bank <> v_account_bank THEN
    RAISE EXCEPTION 'posting to account % (bank %) is not allowed in entry % (bank %)',
        NEW.account_id, v_account_bank, NEW.entry_id, v_entry_bank
        USING ERRCODE = 'check_violation';
END IF;

RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER ledger_posting_bank_matches_entry
    BEFORE INSERT ON ledger_posting
    FOR EACH ROW EXECUTE FUNCTION check_posting_bank_matches_entry();

--Rule: a posting's currency must match its account's currency.
--Checked immediately, before each posting is inserted.

CREATE FUNCTION check_posting_currency_matches_account() RETURNS trigger AS $$
DECLARE
    v_account_currency CHAR(3);
BEGIN
SELECT currency INTO v_account_currency FROM ledger_account WHERE id = NEW.account_id;

-- If the account doesn't exist, let the foreign key report it
IF v_account_currency IS NULL THEN
        RETURN NEW;
END IF;

IF NEW.currency <> v_account_currency THEN
    RAISE EXCEPTION 'posting currency % does not match account % currency %',
        NEW.currency, NEW.account_id, v_account_currency
        USING ERRCODE = 'check_violation';
END IF;

RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER ledger_posting_currency_matches_account
    BEFORE INSERT ON ledger_posting
    FOR EACH ROW EXECUTE FUNCTION check_posting_currency_matches_account();

--Rule: entries and postings are append-only.

CREATE FUNCTION reject_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'check_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER ledger_entry_append_only
    BEFORE UPDATE OR DELETE ON ledger_entry
    FOR EACH ROW EXECUTE FUNCTION reject_change();

CREATE TRIGGER ledger_entry_no_truncate
    BEFORE TRUNCATE ON ledger_entry
    FOR EACH STATEMENT EXECUTE FUNCTION reject_change();

CREATE TRIGGER ledger_posting_append_only
    BEFORE UPDATE OR DELETE ON ledger_posting
    FOR EACH ROW EXECUTE FUNCTION reject_change();

CREATE TRIGGER ledger_posting_no_truncate
    BEFORE TRUNCATE ON ledger_posting
    FOR EACH STATEMENT EXECUTE FUNCTION reject_change();