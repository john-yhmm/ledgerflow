-- What was registered is an expectation and never changes. What was captured is a fact of its own: an operator may accept
-- that the provider took another amount.
ALTER TABLE payments.payment ADD COLUMN captured_amount_minor bigint
    CONSTRAINT payment_captured_amount_positive CHECK (captured_amount_minor > 0);

COMMENT ON COLUMN payments.payment.captured_amount_minor IS
    'What the provider really captured. Differs from amount_minor only if an operator accepted it. NULL until CAPTURED.';

-- Until now, only the registered amount could be captured.
UPDATE payments.payment SET captured_amount_minor = amount_minor WHERE status = 'CAPTURED';

ALTER TABLE payments.payment ADD CONSTRAINT payment_money_when_captured
    CHECK ((status = 'CAPTURED') = (captured_amount_minor IS NOT NULL));

GRANT UPDATE (captured_amount_minor) ON payments.payment TO ledgerflow_app;

ALTER TABLE audit.operator_action DROP CONSTRAINT operator_action_known;
ALTER TABLE audit.operator_action ADD CONSTRAINT operator_action_known CHECK (action IN (
    'PAYMENT_REGISTERED', 'PROVIDER_EVENT_REQUEUED', 'OUTBOX_EVENT_REQUEUED', 'CAPTURE_ENTRY_CORRECTED',
    'CAPTURE_ACCEPTED'));
