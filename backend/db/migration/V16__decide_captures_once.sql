-- A report with an impossible time was treated like one without a time, and any capture of the same amount released it.
-- The same capture always has the same time, so only a missing time may be matched without one. That needs no column.
ALTER TABLE payments.unmatched_capture DROP COLUMN time_is_usable;

-- Serves the operator's list: is the money of this event in suspense, if its payment id could not be read?
CREATE INDEX unmatched_capture_unreadable ON payments.unmatched_capture (unreadable_in_event)
    WHERE unreadable_in_event IS NOT NULL;

-- What was captured, and that money has left suspense, is decided once. Corrections of the ledger believe the payment, so
-- a captured amount that changes later would end up in the books.
CREATE FUNCTION payments.reject_second_decision() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION '% % has been decided and does not change again', TG_TABLE_NAME, OLD.id
        USING ERRCODE = 'restrict_violation', CONSTRAINT = TG_NAME;
END
$$;

CREATE TRIGGER payment_captured_once
    BEFORE UPDATE ON payments.payment
    FOR EACH ROW WHEN (OLD.status = 'CAPTURED'
        AND (OLD.status, OLD.captured_at, OLD.captured_amount_minor)
            IS DISTINCT FROM (NEW.status, NEW.captured_at, NEW.captured_amount_minor))
    EXECUTE FUNCTION payments.reject_second_decision();

CREATE TRIGGER unmatched_capture_released_once
    BEFORE UPDATE ON payments.unmatched_capture
    FOR EACH ROW WHEN (OLD.released_at IS NOT NULL AND OLD.released_at IS DISTINCT FROM NEW.released_at)
    EXECUTE FUNCTION payments.reject_second_decision();
