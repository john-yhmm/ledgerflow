-- Serves Suspense.withdraw: are there other open events about this capture? Without it, every closing reads the whole
-- inbox, which keeps every webhook ever received. The predicate is written as in the query, so the planner can use it.
CREATE INDEX provider_event_open_reports ON payments.provider_event (provider, provider_payment_id)
    WHERE status IN ('RECEIVED', 'QUARANTINED');

-- Only a person closes an event, and only one that waits for a person. Closing one that is being processed, or that is
-- finished, would end it without anybody having looked at it. A closed event is provider_event_closed_once's matter.
CREATE FUNCTION payments.reject_closing_without_quarantine() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    RAISE EXCEPTION 'Event % is % and cannot be closed', OLD.id, OLD.status
        USING ERRCODE = 'restrict_violation', CONSTRAINT = TG_NAME;
END
$$;

CREATE TRIGGER provider_event_closed_from_quarantine
    BEFORE UPDATE ON payments.provider_event
    FOR EACH ROW WHEN (NEW.status = 'CLOSED' AND OLD.status NOT IN ('QUARANTINED', 'CLOSED'))
    EXECUTE FUNCTION payments.reject_closing_without_quarantine();
