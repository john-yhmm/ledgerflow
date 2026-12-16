-- The double-entry journal. Rules that must hold whoever writes are enforced here: see ADR 0004.

CREATE TABLE ledger.ledger_account (
    code     char(4) PRIMARY KEY CONSTRAINT ledger_account_code_digits CHECK (code ~ '^[0-9]{4}$'),
    name     text    NOT NULL UNIQUE,
    type     text    NOT NULL CONSTRAINT ledger_account_type_known
                              CHECK (type IN ('ASSET', 'LIABILITY', 'REVENUE', 'EXPENSE')),
    currency char(3) NOT NULL CONSTRAINT ledger_account_currency_supported CHECK (currency = 'THB')
);

INSERT INTO ledger.ledger_account (code, name, type, currency)
VALUES ('1100', 'Provider receivable', 'ASSET', 'THB'),
       ('2100', 'Order funds held pending fulfilment', 'LIABILITY', 'THB');

CREATE TABLE ledger.journal_entry (
    id              uuid        PRIMARY KEY,
    posting_type    text        NOT NULL CONSTRAINT journal_entry_posting_type_known
                                         CHECK (posting_type IN ('PAYMENT_CAPTURE')),
    source_id       uuid        NOT NULL,
    currency        char(3)     NOT NULL CONSTRAINT journal_entry_currency_supported CHECK (currency = 'THB'),
    total_minor     bigint      NOT NULL CONSTRAINT journal_entry_total_positive CHECK (total_minor > 0),
    effective_at    timestamptz NOT NULL,
    accounting_date date        NOT NULL,
    posted_at       timestamptz NOT NULL DEFAULT now(),
    correlation_id  uuid        NOT NULL,
    CONSTRAINT journal_entry_one_per_fact UNIQUE (posting_type, source_id)
);

COMMENT ON COLUMN ledger.journal_entry.source_id IS
    'The business fact this entry records. For PAYMENT_CAPTURE: the payment id. Never a webhook id.';
COMMENT ON COLUMN ledger.journal_entry.accounting_date IS
    'Day in Asia/Bangkok on which the entry counts.';

CREATE TABLE ledger.journal_line (
    entry_id     uuid     NOT NULL REFERENCES ledger.journal_entry (id),
    line_no      smallint NOT NULL,
    account_code char(4)  NOT NULL REFERENCES ledger.ledger_account (code),
    side         char(1)  NOT NULL CONSTRAINT journal_line_side_known CHECK (side IN ('D', 'C')),
    amount_minor bigint   NOT NULL CONSTRAINT journal_line_amount_positive CHECK (amount_minor > 0),
    payment_id   uuid     NOT NULL,
    PRIMARY KEY (entry_id, line_no)
);

-- Balance ------------------------------------------------------------------------------------------------------------

-- Debits and credits must each equal the total on the entry. Comparing them only with each other would accept an entry
-- without lines, and would allow a balanced pair of lines to be added to a posted entry.
CREATE FUNCTION ledger.check_entry_is_balanced() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    checked_entry uuid;
    total         bigint;
    debits        numeric;
    credits       numeric;
BEGIN
    IF TG_TABLE_NAME = 'journal_entry' THEN
        checked_entry := NEW.id;
    ELSE
        checked_entry := NEW.entry_id;
    END IF;

    SELECT e.total_minor INTO STRICT total FROM ledger.journal_entry e WHERE e.id = checked_entry;

    -- sum() over no rows is NULL, and IF treats a NULL condition as false. Without coalesce, an entry with no lines
    -- or with one side missing would be accepted.
    SELECT coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'D'), 0),
           coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'C'), 0)
    INTO debits, credits
    FROM ledger.journal_line l
    WHERE l.entry_id = checked_entry;

    IF debits <> total OR credits <> total THEN
        RAISE EXCEPTION 'Journal entry % is not balanced: total %, debits %, credits %',
            checked_entry, total, debits, credits
            USING ERRCODE = 'check_violation', CONSTRAINT = 'journal_entry_balanced';
    END IF;
    RETURN NULL;
END
$$;

-- Deferred to the commit, because an entry is several rows and is incomplete until the last one is written.
-- Both tables need the trigger: the entry's catches an entry without lines, the lines' catches lines added later.
CREATE CONSTRAINT TRIGGER journal_entry_balanced
    AFTER INSERT ON ledger.journal_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.check_entry_is_balanced();

CREATE CONSTRAINT TRIGGER journal_line_balanced
    AFTER INSERT ON ledger.journal_line
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.check_entry_is_balanced();

-- Immutability -------------------------------------------------------------------------------------------------------

CREATE FUNCTION ledger.reject_journal_change() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION 'Posted journal rows never change. % on % refused; post a reversal instead.', TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation', CONSTRAINT = 'journal_is_immutable';
END
$$;

CREATE TRIGGER journal_entry_immutable
    BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger.journal_entry
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_journal_change();

CREATE TRIGGER journal_line_immutable
    BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger.journal_line
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_journal_change();

-- Privileges ---------------------------------------------------------------------------------------------------------

GRANT SELECT ON ledger.ledger_account, ledger.journal_entry, ledger.journal_line TO ledgerflow_app;

-- Without posted_at, so that the application cannot back-date an entry.
GRANT INSERT (id, posting_type, source_id, currency, total_minor, effective_at, accounting_date, correlation_id)
    ON ledger.journal_entry TO ledgerflow_app;
GRANT INSERT (entry_id, line_no, account_code, side, amount_minor, payment_id)
    ON ledger.journal_line TO ledgerflow_app;
