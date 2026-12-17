-- Captures that the provider reported and that could not be applied to a payment: one row for each capture, although
-- several webhooks may report it. The id is the source_id of the suspense entry in the ledger.
CREATE TABLE payments.unmatched_capture (
    id                  uuid        PRIMARY KEY,
    provider            text        NOT NULL,
    provider_payment_id text,
    unreadable_in_event uuid        REFERENCES payments.provider_event (id),
    occurred_at         timestamptz,
    time_is_usable      boolean     NOT NULL,
    amount_minor        bigint      NOT NULL CONSTRAINT unmatched_capture_amount_positive CHECK (amount_minor > 0),
    currency            char(3)     NOT NULL CONSTRAINT unmatched_capture_currency_supported CHECK (currency = 'THB'),
    created_at          timestamptz NOT NULL DEFAULT now(),
    released_at         timestamptz,

    -- What makes two reports the same capture. Two missing times count as equal, as they do in the operator's totals.
    CONSTRAINT unmatched_capture_one_per_capture UNIQUE NULLS NOT DISTINCT
        (provider, provider_payment_id, occurred_at, amount_minor, currency, unreadable_in_event),
    CONSTRAINT unmatched_capture_payment_or_event
        CHECK ((provider_payment_id IS NULL) = (unreadable_in_event IS NOT NULL))
);

COMMENT ON COLUMN payments.unmatched_capture.provider_payment_id IS 'NULL if it could not be read.';
COMMENT ON COLUMN payments.unmatched_capture.unreadable_in_event IS
    'The event, if the payment id could not be read. It keeps two such captures apart. NULL otherwise.';
COMMENT ON COLUMN payments.unmatched_capture.occurred_at IS 'As reported. NULL if missing or unreadable.';
COMMENT ON COLUMN payments.unmatched_capture.time_is_usable IS
    'False if occurred_at is missing or cannot be true. Such a capture is matched by payment and amount alone.';
COMMENT ON COLUMN payments.unmatched_capture.released_at IS
    'When the money left suspense because its payment was captured. NULL: it is still there.';

GRANT SELECT ON payments.unmatched_capture TO ledgerflow_app;
GRANT INSERT (id, provider, provider_payment_id, unreadable_in_event, occurred_at, time_is_usable, amount_minor, currency)
    ON payments.unmatched_capture TO ledgerflow_app;
GRANT UPDATE (released_at) ON payments.unmatched_capture TO ledgerflow_app;
