-- What others must be told. Written in the transaction of the change it announces, sent afterwards.
CREATE TABLE messaging.outbox_event (
    id              uuid        PRIMARY KEY,
    type            text        NOT NULL CONSTRAINT outbox_event_type_known CHECK (type IN ('payment.captured')),
    subject_id      uuid        NOT NULL,
    payload         text        NOT NULL,
    correlation_id  uuid        NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),

    status          text        NOT NULL DEFAULT 'PENDING' CONSTRAINT outbox_event_status_known
                                         CHECK (status IN ('PENDING', 'PUBLISHED', 'DEAD')),
    attempts        integer     NOT NULL DEFAULT 0,
    attempt_limit   integer     NOT NULL DEFAULT 15,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_error      text,
    finished_at     timestamptz,

    CONSTRAINT outbox_event_one_per_subject UNIQUE (type, subject_id),
    CONSTRAINT outbox_event_finished_when_not_pending CHECK ((status = 'PENDING') = (finished_at IS NULL))
);

COMMENT ON COLUMN messaging.outbox_event.id IS
    'Sent as webhook-id. The same for every delivery attempt, so that the receiver can deduplicate.';
COMMENT ON COLUMN messaging.outbox_event.payload IS
    'The exact text that is signed and sent. Not jsonb, which would not keep it unchanged.';

-- Serves the relay: the next event that is due.
CREATE INDEX outbox_event_due ON messaging.outbox_event (next_attempt_at) WHERE status = 'PENDING';

GRANT SELECT ON messaging.outbox_event TO ledgerflow_app;
GRANT INSERT (id, type, subject_id, payload, correlation_id) ON messaging.outbox_event TO ledgerflow_app;
GRANT UPDATE (status, attempts, attempt_limit, next_attempt_at, last_error, finished_at)
    ON messaging.outbox_event TO ledgerflow_app;
