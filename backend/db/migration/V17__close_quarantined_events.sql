-- A person decided that this event will never be processed. Not IGNORED: that is what the program decides by itself.
ALTER TABLE payments.provider_event DROP CONSTRAINT provider_event_status_known;
ALTER TABLE payments.provider_event ADD CONSTRAINT provider_event_status_known
    CHECK (status IN ('RECEIVED', 'PROCESSED', 'IGNORED', 'QUARANTINED', 'CLOSED'));

-- A closed event keeps the reason of its quarantine. Why it was closed is in the audit log.
ALTER TABLE payments.provider_event DROP CONSTRAINT provider_event_reason_given;
ALTER TABLE payments.provider_event ADD CONSTRAINT provider_event_reason_given
    CHECK (status NOT IN ('IGNORED', 'QUARANTINED', 'CLOSED') OR reason_code IS NOT NULL);

-- Money may have left the books because of this decision. An event that came back to life could not bring it back.
CREATE TRIGGER provider_event_closed_once
    BEFORE UPDATE ON payments.provider_event
    FOR EACH ROW WHEN (OLD.status = 'CLOSED')
    EXECUTE FUNCTION payments.reject_second_decision();

COMMENT ON COLUMN payments.unmatched_capture.released_at IS
    'When the money left suspense: its payment was captured, or the last event about it was closed. NULL: still there.';

ALTER TABLE audit.operator_action DROP CONSTRAINT operator_action_known;
ALTER TABLE audit.operator_action ADD CONSTRAINT operator_action_known CHECK (action IN (
    'PAYMENT_REGISTERED', 'PROVIDER_EVENT_REQUEUED', 'OUTBOX_EVENT_REQUEUED', 'CAPTURE_ENTRY_CORRECTED',
    'CAPTURE_ACCEPTED', 'PROVIDER_EVENT_CLOSED'));
