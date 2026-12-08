INSERT INTO ledger_account (bank, category, code, name, account_type, currency, allow_negative) VALUES
                                                                                                    ('HARBOUR', 'CUSTOMER', NULL,                 'Sam''s account',     'LIABILITY', 'AUD', false),
                                                                                                    ('HARBOUR', 'INTERNAL', 'CASH',               'Cash',               'ASSET',     'AUD', true),
                                                                                                    ('HARBOUR', 'INTERNAL', 'PAYABLE_TO_NETWORK', 'Payable to network', 'LIABILITY', 'AUD', true),
                                                                                                    ('LANEWAY', 'MERCHANT', NULL,                 'Bean Co''s account', 'LIABILITY', 'AUD', false);

SELECT id, bank, name FROM ledger_account;

INSERT INTO ledger_entry (bank, cause_kind, cause_id, description)
VALUES ('HARBOUR', 'DEPOSIT', 1, 'Sam deposits $200');

INSERT INTO ledger_posting (entry_id, account_id, amount, currency) VALUES
                                                                        (1, 1, -200, 'AUD'),
                                                                        (1, 2,  200, 'AUD');

INSERT INTO ledger_entry (bank, cause_kind, cause_id, description)
VALUES ('HARBOUR', 'CAPTURE', 7, 'Capture of authorisation 7');

INSERT INTO ledger_posting (entry_id, account_id, amount, currency) VALUES
                                                                        (2, 1,  50, 'AUD'),
                                                                        (2, 3, -50, 'AUD');

SELECT a.name, SUM(p.amount) AS stored_sum
FROM ledger_posting p
         JOIN ledger_account a ON a.id = p.account_id
GROUP BY a.name;

--These tests should all fail
--Same capture twice
INSERT INTO ledger_entry (bank, cause_kind, cause_id) VALUES ('HARBOUR', 'CAPTURE', 7);

--Fraction of a cent
INSERT INTO ledger_posting (entry_id, account_id, amount, currency) VALUES (2, 1, 50.005, 'AUD');

--Wrong cause kind
INSERT INTO ledger_entry (bank, cause_kind, cause_id) VALUES ('HARBOUR', 'Capture', 8);

--Zero amount
INSERT INTO ledger_posting (entry_id, account_id, amount, currency) VALUES (2, 1, 0, 'AUD');

--Account that doesn't exist
INSERT INTO ledger_posting (entry_id, account_id, amount, currency) VALUES (2, 999, 10, 'AUD');

--Second CASH at Harbour
INSERT INTO ledger_account (bank, category, code, name, account_type, currency) VALUES ('HARBOUR', 'INTERNAL', 'CASH', 'Cash 2', 'ASSET', 'AUD');

--Internal account with no code
INSERT INTO ledger_account (bank, category, code, name, account_type, currency) VALUES ('HARBOUR', 'INTERNAL', NULL, 'Mystery', 'ASSET', 'AUD');

--Lowercase currency
INSERT INTO ledger_posting (entry_id, account_id, amount, currency) VALUES (2, 1, 10, 'aud');

--For V2
--One-sided entry (sum isn't zero)
INSERT INTO ledger_entry (bank, cause_kind, cause_id) VALUES ('HARBOUR', 'CAPTURE', 8); then INSERT INTO ledger_posting (entry_id, account_id, amount, currency) VALUES (3, 1, 50, 'AUD');

--Posting to another bank's account
INSERT INTO ledger_posting (entry_id, account_id, amount, currency) VALUES (2, 4, 10, 'AUD'); --(account 4 is at Laneway, entry 2 is Harbour's)

--Editing history
UPDATE ledger_posting SET amount = 1000 WHERE id = 1;

--Currency that doesn't match the account
INSERT INTO ledger_posting (entry_id, account_id, amount, currency) VALUES (2, 1, 10, 'USD');