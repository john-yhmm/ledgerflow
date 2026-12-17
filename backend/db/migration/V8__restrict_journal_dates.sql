-- The books open on 1 January 2026. An earlier date is a mistake, for example a time that was never set.
ALTER TABLE ledger.journal_entry ADD CONSTRAINT journal_entry_within_books
    CHECK (accounting_date >= DATE '2026-01-01');

-- An entry never counts before the day it happened in Bangkok. It may count later, once periods can be closed.
ALTER TABLE ledger.journal_entry ADD CONSTRAINT journal_entry_not_backdated
    CHECK (accounting_date >= (effective_at AT TIME ZONE 'Asia/Bangkok')::date);
