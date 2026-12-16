-- What operators did. The application can add rows and read them, but never change them.
CREATE TABLE audit.operator_action (
    id           bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    operator     text        NOT NULL,
    action       text        NOT NULL CONSTRAINT operator_action_known CHECK (action IN (
                                 'PAYMENT_REGISTERED', 'PROVIDER_EVENT_REQUEUED', 'OUTBOX_EVENT_REQUEUED')),
    subject_id   uuid        NOT NULL,
    reason       text,
    performed_at timestamptz NOT NULL DEFAULT now(),
    -- Registering a payment needs no reason. Repeating work that failed does.
    -- coalesce, because a CHECK that evaluates to NULL counts as passed.
    CONSTRAINT operator_action_reason_given
        CHECK (action = 'PAYMENT_REGISTERED' OR length(trim(coalesce(reason, ''))) > 0)
);

GRANT SELECT ON audit.operator_action TO ledgerflow_app;
GRANT INSERT (operator, action, subject_id, reason) ON audit.operator_action TO ledgerflow_app;

-- What we expect to be paid, and what the provider has reported so far.
CREATE TABLE payments.payment (
    id                  uuid        PRIMARY KEY,
    provider            text        NOT NULL CONSTRAINT payment_provider_length CHECK (length(provider) BETWEEN 1 AND 32),
    provider_payment_id text        NOT NULL CONSTRAINT payment_provider_payment_id_length
                                             CHECK (length(provider_payment_id) BETWEEN 1 AND 64),
    order_reference     text        NOT NULL CONSTRAINT payment_order_reference_length
                                             CHECK (length(order_reference) BETWEEN 1 AND 64),
    amount_minor        bigint      NOT NULL CONSTRAINT payment_amount_positive CHECK (amount_minor > 0),
    currency            char(3)     NOT NULL CONSTRAINT payment_currency_supported CHECK (currency = 'THB'),
    status              text        NOT NULL CONSTRAINT payment_status_known
                                             CHECK (status IN ('PENDING', 'AUTHORIZED', 'FAILED', 'CAPTURED')),
    version             bigint      NOT NULL,
    created_at          timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT payment_one_per_provider_payment UNIQUE (provider, provider_payment_id)
);

GRANT SELECT ON payments.payment TO ledgerflow_app;
GRANT INSERT (id, provider, provider_payment_id, order_reference, amount_minor, currency, status, version)
    ON payments.payment TO ledgerflow_app;
-- The expected amount is the only thing a capture is checked against, so it never changes after registration.
GRANT UPDATE (status, version) ON payments.payment TO ledgerflow_app;
