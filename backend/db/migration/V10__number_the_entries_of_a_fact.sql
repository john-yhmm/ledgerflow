-- A wrong entry is never changed. It is reversed and posted again, and the entries of one business fact are numbered:
-- 1 is the first posting, 2 reverses it, 3 is the new posting, 4 would reverse that one. See ADR 0012.

ALTER TABLE ledger.journal_entry
    ADD COLUMN revision smallint NOT NULL DEFAULT 1
        CONSTRAINT journal_entry_revision_positive CHECK (revision > 0),
    ADD COLUMN is_reversal boolean NOT NULL GENERATED ALWAYS AS (revision % 2 = 0) STORED,
    -- NULL for the first posting, which follows nothing.
    ADD COLUMN previous_revision smallint GENERATED ALWAYS AS (nullif(revision - 1, 0)) STORED;

COMMENT ON COLUMN ledger.journal_entry.revision IS
    'Position in the history of this fact. Odd: a posting. Even: the reversal of the entry before it.';

-- One entry per fact and revision: an entry is reversed at most once, and replaced at most once.
ALTER TABLE ledger.journal_entry DROP CONSTRAINT journal_entry_one_per_fact;
ALTER TABLE ledger.journal_entry
    ADD CONSTRAINT journal_entry_one_per_fact UNIQUE (posting_type, source_id, revision);

-- No gaps: a new posting needs the reversal before it. Without this, revision 3 could be added to revision 1, and the
-- money would be in the books twice.
ALTER TABLE ledger.journal_entry
    ADD CONSTRAINT journal_entry_follows_previous FOREIGN KEY (posting_type, source_id, previous_revision)
        REFERENCES ledger.journal_entry (posting_type, source_id, revision);

-- A reversal has the same lines as the entry before it, with the sides exchanged.
CREATE FUNCTION ledger.check_reversal_is_mirror() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    reversed_id       uuid;
    reversed_currency char(3);
BEGIN
    SELECT e.id, e.currency INTO STRICT reversed_id, reversed_currency
    FROM ledger.journal_entry e
    WHERE e.posting_type = NEW.posting_type AND e.source_id = NEW.source_id AND e.revision = NEW.previous_revision;

    -- FULL JOIN, so that a line that exists on one side only is a difference too. The totals need no comparison:
    -- equal lines have equal sums, and journal_entry_balanced ties each total to its lines.
    IF reversed_currency <> NEW.currency OR EXISTS (
        SELECT
        FROM (SELECT * FROM ledger.journal_line WHERE entry_id = reversed_id) original
        FULL JOIN (SELECT * FROM ledger.journal_line WHERE entry_id = NEW.id) mirror USING (line_no)
        WHERE (original.account_code, original.amount_minor, original.payment_id)
                IS DISTINCT FROM (mirror.account_code, mirror.amount_minor, mirror.payment_id)
           OR original.side = mirror.side
    ) THEN
        RAISE EXCEPTION 'Journal entry % is not the exact reversal of %', NEW.id, reversed_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'journal_entry_reversal_is_mirror';
    END IF;
    RETURN NULL;
END
$$;

-- Deferred, because the lines are written after the entry. The lines need no trigger of their own here: a line added
-- after this check makes its entry unbalanced, and journal_line_balanced refuses that.
CREATE CONSTRAINT TRIGGER journal_entry_reversal_is_mirror
    AFTER INSERT ON ledger.journal_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.is_reversal)
    EXECUTE FUNCTION ledger.check_reversal_is_mirror();

-- Not the generated columns: PostgreSQL calculates them.
GRANT INSERT (revision) ON ledger.journal_entry TO ledgerflow_app;
