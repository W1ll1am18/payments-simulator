CREATE TABLE bank (
    code TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE
);

INSERT INTO bank (code, name) VALUES
    ('HARBOUR', 'Harbour Bank'),   -- issuer (Sam's bank)
    ('LANEWAY', 'Laneway Bank');   -- acquirer (Bean Co's bank)


CREATE TABLE account_type (
    code           TEXT PRIMARY KEY,
    normal_balance TEXT NOT NULL,

    CONSTRAINT account_type_normal_balance_valid
    CHECK (normal_balance IN ('DEBIT', 'CREDIT'))
);

INSERT INTO account_type (code, normal_balance) VALUES
    ('ASSET',     'DEBIT'),
    ('LIABILITY', 'CREDIT'),
    ('EQUITY',    'CREDIT'),
    ('REVENUE',   'CREDIT'),
    ('EXPENSE',   'DEBIT');


CREATE TABLE account_category (
    code        TEXT PRIMARY KEY,
    description TEXT NOT NULL
);

INSERT INTO account_category (code, description) VALUES
    ('CUSTOMER', 'Account held by a cardholder'),
    ('MERCHANT', 'Account held by a merchant'),
    ('INTERNAL', 'Account owned by the bank itself');


CREATE TABLE cause_kind (
    code        TEXT PRIMARY KEY,
    description TEXT NOT NULL
);

INSERT INTO cause_kind (code, description) VALUES
    ('DEPOSIT',    'Customer deposits money'),
    ('CAPTURE',    'A held payment is charged'),
    ('REFUND',     'Money returned to a customer'),
    ('SETTLEMENT', 'Banks pay each other'),
    ('REVERSAL',   'Undoes a previous entry');

------------------------------ LEDGER TABLES

CREATE TABLE ledger_account (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    bank           TEXT NOT NULL REFERENCES bank(code),
    category       TEXT NOT NULL REFERENCES account_category(code),
    code           TEXT,
    name           TEXT NOT NULL,
    account_type   TEXT NOT NULL REFERENCES account_type(code),
    currency       CHAR(3) NOT NULL,
    allow_negative BOOLEAN NOT NULL DEFAULT false,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT account_currency_format       CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT account_code_unique_per_bank  UNIQUE (bank, code),
    CONSTRAINT account_code_only_if_internal CHECK ((category = 'INTERNAL') = (code IS NOT NULL))
);

CREATE TABLE ledger_entry (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    bank        TEXT NOT NULL REFERENCES bank(code),
    cause_kind  TEXT NOT NULL REFERENCES cause_kind(code),
    cause_id    BIGINT NOT NULL,
    description TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT entry_cause_posted_once UNIQUE (bank, cause_kind, cause_id)
);

CREATE TABLE ledger_posting (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entry_id   BIGINT NOT NULL REFERENCES ledger_entry(id),
    account_id BIGINT NOT NULL REFERENCES ledger_account(id),
    amount     NUMERIC(19, 4) NOT NULL,
    currency   CHAR(3) NOT NULL,

    CONSTRAINT posting_currency_format    CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT posting_amount_not_zero    CHECK (amount <> 0),
    CONSTRAINT posting_amount_whole_cents CHECK (amount = round(amount, 2))
);

CREATE INDEX idx_ledger_posting_entry   ON ledger_posting(entry_id);
CREATE INDEX idx_ledger_posting_account ON ledger_posting(account_id);