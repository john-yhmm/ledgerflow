-- Two captures of one payment can only be told apart by their time. Without it, a second charge looks like a repetition.
ALTER TABLE payments.payment ADD COLUMN captured_at timestamptz;

UPDATE payments.payment p
SET captured_at = e.effective_at
FROM ledger.journal_entry e
WHERE e.posting_type = 'PAYMENT_CAPTURE' AND e.source_id = p.id;

ALTER TABLE payments.payment ADD CONSTRAINT payment_captured_at_when_captured
    CHECK ((status = 'CAPTURED') = (captured_at IS NOT NULL));

GRANT UPDATE (captured_at) ON payments.payment TO ledgerflow_app;

ALTER TABLE payments.provider_event ADD COLUMN occurred_at timestamptz;

COMMENT ON COLUMN payments.provider_event.occurred_at IS
    'When the event happened, according to the body. NULL if it was missing, unreadable or not read yet.';

GRANT UPDATE (occurred_at) ON payments.provider_event TO ledgerflow_app;

-- Serves the metric that counts failures reported after a capture. Such rows are rare, so the index stays small.
CREATE INDEX provider_event_failed_after_capture ON payments.provider_event (finished_at)
    WHERE reason_code = 'FAILED_AFTER_CAPTURE';
