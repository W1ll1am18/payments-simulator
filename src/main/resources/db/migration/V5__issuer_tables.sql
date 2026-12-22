-- V5: the issuer's tables
------------------------------ LOOKUP

CREATE TABLE authorisation_status (
    code        TEXT PRIMARY KEY,
    description TEXT NOT NULL
);

INSERT INTO authorisation_status (code, description) VALUES
    ('APPROVED', 'Hold placed: money reserved, nothing moved yet'),
    ('DECLINED', 'Refused when the card was tapped: nothing held'),
    ('CAPTURED', 'Merchant charged it: money moved in the ledger'),
    ('RELEASED', 'Merchant cancelled: hold removed, nothing moved'),
    ('EXPIRED',  'Deadline passed with no capture or release');

------------------------------ CARDHOLDERS AND CARDS

CREATE TABLE issuer_cardholder (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name       TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE issuer_card (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    cardholder_id     BIGINT NOT NULL REFERENCES issuer_cardholder(id),
    ledger_account_id BIGINT NOT NULL REFERENCES ledger_account(id),
    -- Fake numbers only. In production this would be a token (PCI DSS rules),
    -- with only the last four digits visible.
    card_number       TEXT NOT NULL UNIQUE,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT card_number_16_digits CHECK (card_number ~ '^[0-9]{16}$'),
    -- Lets an authorisation prove its account really is its card's account (see below).
    CONSTRAINT card_with_account UNIQUE (id, ledger_account_id)
);

------------------------------ DEPOSITS

-- Money coming into an account (scenario setup, salary, transfers in).
-- Its id is the ledger cause (DEPOSIT, id), so every deposit entry points to a real event.
CREATE TABLE issuer_deposit (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ledger_account_id BIGINT NOT NULL REFERENCES ledger_account(id),
    amount            NUMERIC(19, 2) NOT NULL,
    currency          CHAR(3) NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT deposit_amount_positive CHECK (amount > 0),
    CONSTRAINT deposit_currency_format CHECK (currency ~ '^[A-Z]{3}$')
);

------------------------------ AUTHORISATIONS (an approved one is a hold)

-- Its id is also the ledger cause (CAPTURE, id): a hold is captured once, so the id is unique per capture. The Hold itself
CREATE TABLE issuer_authorisation (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    card_id           BIGINT NOT NULL,
    -- Copied from the card when the hold is placed, so holds are summed per account
    -- (one account can have several cards).
    ledger_account_id BIGINT NOT NULL,
    amount            NUMERIC(19, 2) NOT NULL,
    currency          CHAR(3) NOT NULL,
    merchant          TEXT NOT NULL,
    status            TEXT NOT NULL REFERENCES authorisation_status(code),
    decline_reason    TEXT,
    captured_amount   NUMERIC(19, 2),
    expires_at        TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),

    -- The copied account must be the card's account.
    CONSTRAINT authorisation_card_and_account
      FOREIGN KEY (card_id, ledger_account_id) REFERENCES issuer_card (id, ledger_account_id),

    CONSTRAINT authorisation_amount_positive CHECK (amount > 0),
    CONSTRAINT authorisation_currency_format CHECK (currency ~ '^[A-Z]{3}$'),

    -- A declined row has a reason and no deadline; every other row has a deadline and no reason.
    CONSTRAINT authorisation_reason_only_if_declined
        CHECK ((status = 'DECLINED') = (decline_reason IS NOT NULL)),
    CONSTRAINT authorisation_deadline_unless_declined
        CHECK ((status = 'DECLINED') = (expires_at IS NULL)),

    -- Only a captured row has a captured amount, and it can never be more than the hold.
    CONSTRAINT authorisation_captured_amount_only_if_captured
        CHECK ((status = 'CAPTURED') = (captured_amount IS NOT NULL)),
    CONSTRAINT authorisation_capture_within_hold
        CHECK (captured_amount IS NULL OR (captured_amount > 0 AND captured_amount <= amount))
);

-- Holds are summed per account inside SERIALIZABLE transactions. Without this index,
-- Postgres would scan the whole table and every hold would clash with every other (decision 6).
CREATE INDEX idx_issuer_authorisation_account ON issuer_authorisation(ledger_account_id);

------------------------------ ACTIVE HOLDS

-- One definition of an active hold (decision 5). Every money query reads holds through this view.
-- Capture and release update through it, so an expired, released or already captured hold
-- matches 0 rows, and 0 rows means refuse (decision 9).
-- No WITH CHECK OPTION: a capture moves the row out of the view, and that option would block it.
CREATE VIEW issuer_active_hold AS
SELECT *
FROM issuer_authorisation
WHERE status = 'APPROVED'
    AND expires_at > now();