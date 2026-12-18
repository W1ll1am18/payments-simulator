-- V6: each bank's own internal accounts exist from the start.
-- Code finds them by (bank, code), never by row id.
INSERT INTO ledger_account (bank, category, code, name, account_type, currency, allow_negative) VALUES
    ('NAP', 'INTERNAL', 'CASH',               'Cash',               'ASSET',     'AUD', true),
    ('NAP', 'INTERNAL', 'PAYABLE_TO_NETWORK', 'Payable to network', 'LIABILITY', 'AUD', true);