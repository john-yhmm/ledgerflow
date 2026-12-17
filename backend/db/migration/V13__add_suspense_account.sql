-- Money that the provider reports and that we cannot match to a payment is booked here until somebody knows whose it is.
INSERT INTO ledger.ledger_account (code, name, type, currency)
VALUES ('2900', 'Unmatched receipts', 'LIABILITY', 'THB');

ALTER TABLE ledger.journal_entry DROP CONSTRAINT journal_entry_posting_type_known;
ALTER TABLE ledger.journal_entry ADD CONSTRAINT journal_entry_posting_type_known
    CHECK (posting_type IN ('PAYMENT_CAPTURE', 'UNMATCHED_CAPTURE'));

COMMENT ON COLUMN ledger.journal_entry.source_id IS
    'The business fact this entry records, never a webhook id. PAYMENT_CAPTURE: the payment. '
    'UNMATCHED_CAPTURE: the row in payments.unmatched_capture.';

-- NULL: nobody knows yet which payment the line belongs to. Only the two accounts of a suspense entry may say that.
ALTER TABLE ledger.journal_line ALTER COLUMN payment_id DROP NOT NULL;
ALTER TABLE ledger.journal_line ADD CONSTRAINT journal_line_payment_known
    CHECK (payment_id IS NOT NULL OR account_code IN ('1100', '2900'));
