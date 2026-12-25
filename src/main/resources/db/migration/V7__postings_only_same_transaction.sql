-- V7: an entry is finished once it commits. (Once and done)
-- Append only blocks changing or deleting lines. This also blocks adding new lines to an old entry including balanced lines.
CREATE FUNCTION posting_same_transaction_as_entry() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- xmin is a hidden column on every row: the id of the transaction that created it.
    IF EXISTS (SELECT 1 FROM ledger_entry
               WHERE id = NEW.entry_id
                 AND xmin <> pg_current_xact_id()::xid) THEN
        RAISE EXCEPTION 'entry % is already committed: post a new entry instead', NEW.entry_id;
END IF;
RETURN NEW;
END $$;

CREATE TRIGGER posting_same_transaction_as_entry
    BEFORE INSERT ON ledger_posting
    FOR EACH ROW EXECUTE FUNCTION posting_same_transaction_as_entry();