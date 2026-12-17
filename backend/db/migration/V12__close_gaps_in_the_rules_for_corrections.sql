-- V10 says that the totals need no comparison, and that any line added after the check makes its entry unbalanced. Both
-- hold only if the two entries are complete when the check runs. SET CONSTRAINTS lets every writer run it earlier, add
-- lines afterwards, and commit a "reversal" that is balanced but is no mirror.
--
-- The check now requires a complete reversal. Its lines are those of the original and the totals are equal, so the
-- original is complete as well, and a line added later to either of them breaks its balance.
CREATE OR REPLACE FUNCTION ledger.check_reversal_is_mirror() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    original ledger.journal_entry%ROWTYPE;
    debits   numeric;
    credits  numeric;
BEGIN
    SELECT e.* INTO STRICT original
    FROM ledger.journal_entry e
    WHERE e.posting_type = NEW.posting_type AND e.source_id = NEW.source_id AND e.revision = NEW.previous_revision;

    -- Earlier, the days between the two would show money that left without having arrived.
    IF NEW.accounting_date < original.accounting_date THEN
        RAISE EXCEPTION 'Journal entry % counts before the entry % that it reverses', NEW.id, original.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'journal_entry_reversal_not_before_original';
    END IF;

    SELECT coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'D'), 0),
           coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'C'), 0)
    INTO debits, credits
    FROM ledger.journal_line l
    WHERE l.entry_id = NEW.id;

    IF NEW.currency <> original.currency OR NEW.total_minor <> original.total_minor
        OR debits <> NEW.total_minor OR credits <> NEW.total_minor
        OR EXISTS (
            SELECT
            FROM (SELECT * FROM ledger.journal_line WHERE entry_id = original.id) reversed
            FULL JOIN (SELECT * FROM ledger.journal_line WHERE entry_id = NEW.id) mirror USING (line_no)
            WHERE (reversed.account_code, reversed.amount_minor, reversed.payment_id)
                    IS DISTINCT FROM (mirror.account_code, mirror.amount_minor, mirror.payment_id)
               OR reversed.side = mirror.side)
    THEN
        RAISE EXCEPTION 'Journal entry % is not the exact reversal of %', NEW.id, original.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'journal_entry_reversal_is_mirror';
    END IF;
    RETURN NULL;
END
$$;

-- A correction never changes the books of a past day. The five minutes allow for a difference between the clocks of the
-- application and the database around midnight. A first posting may count on a past day: webhooks arrive late.
ALTER TABLE ledger.journal_entry ADD CONSTRAINT journal_entry_correction_not_backdated
    CHECK (revision = 1
        OR accounting_date >= ((posted_at AT TIME ZONE 'Asia/Bangkok') - interval '5 minutes')::date);
