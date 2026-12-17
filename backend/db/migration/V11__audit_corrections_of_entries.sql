-- Corrections of journal entries are operator actions. operator_action_reason_given already requires a reason for them.
ALTER TABLE audit.operator_action DROP CONSTRAINT operator_action_known;
ALTER TABLE audit.operator_action ADD CONSTRAINT operator_action_known CHECK (action IN (
    'PAYMENT_REGISTERED', 'PROVIDER_EVENT_REQUEUED', 'OUTBOX_EVENT_REQUEUED', 'CAPTURE_ENTRY_CORRECTED'));
