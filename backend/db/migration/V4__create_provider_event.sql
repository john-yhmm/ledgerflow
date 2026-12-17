-- The inbox: every verified webhook, exactly as it arrived, and what became of it.
CREATE TABLE payments.provider_event (
    id                    uuid        PRIMARY KEY,

    -- Evidence. Written once; the application has no privilege to change it.
    provider              text        NOT NULL CONSTRAINT provider_event_provider_length
                                               CHECK (length(provider) BETWEEN 1 AND 32),
    webhook_id            text        NOT NULL CONSTRAINT provider_event_webhook_id_length
                                               CHECK (length(webhook_id) BETWEEN 1 AND 64),
    body                  bytea       NOT NULL CONSTRAINT provider_event_body_size CHECK (length(body) <= 65536),
    body_sha256           bytea       NOT NULL GENERATED ALWAYS AS (sha256(body)) STORED,
    sent_at               timestamptz NOT NULL,
    signature             text        NOT NULL,
    key_id                text        NOT NULL,
    correlation_id        uuid        NOT NULL,
    received_at           timestamptz NOT NULL DEFAULT now(),

    -- Processing.
    status                text        NOT NULL DEFAULT 'RECEIVED' CONSTRAINT provider_event_status_known
                                               CHECK (status IN ('RECEIVED', 'PROCESSED', 'IGNORED', 'QUARANTINED')),
    reason_code           text,
    attempts              integer     NOT NULL DEFAULT 0,
    attempt_limit         integer     NOT NULL DEFAULT 10,
    next_attempt_at       timestamptz NOT NULL DEFAULT now(),
    last_error            text,
    finished_at           timestamptz,

    -- What the body says, as far as it could be read. NULL means it was missing, unreadable or not read yet.
    event_type            text,
    provider_payment_id   text,
    reported_amount_minor bigint,
    reported_currency     text,

    -- With the body in the key, a provider that reuses an id for different content loses nothing.
    CONSTRAINT provider_event_one_per_delivery UNIQUE (provider, webhook_id, body_sha256),
    CONSTRAINT provider_event_reason_given
        CHECK (status NOT IN ('IGNORED', 'QUARANTINED') OR reason_code IS NOT NULL),
    CONSTRAINT provider_event_finished_when_not_waiting
        CHECK ((status = 'RECEIVED') = (finished_at IS NULL))
);

COMMENT ON COLUMN payments.provider_event.sent_at IS 'The webhook-timestamp header: when this delivery was attempted.';
COMMENT ON COLUMN payments.provider_event.attempts IS
    'Number of claims so far. Never goes down, so it also identifies the latest claim.';

-- Serves the worker: the next event that is due.
CREATE INDEX provider_event_due ON payments.provider_event (next_attempt_at) WHERE status = 'RECEIVED';
-- Serves the operator: the list of quarantined events.
CREATE INDEX provider_event_quarantined ON payments.provider_event (received_at) WHERE status = 'QUARANTINED';

GRANT SELECT ON payments.provider_event TO ledgerflow_app;
GRANT INSERT (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id)
    ON payments.provider_event TO ledgerflow_app;
GRANT UPDATE (status, reason_code, attempts, attempt_limit, next_attempt_at, last_error, finished_at,
              event_type, provider_payment_id, reported_amount_minor, reported_currency)
    ON payments.provider_event TO ledgerflow_app;
