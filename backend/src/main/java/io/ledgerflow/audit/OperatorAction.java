package io.ledgerflow.audit;

/** Things an operator can do that change something. Stored by name. */
public enum OperatorAction {
    PAYMENT_REGISTERED,
    PROVIDER_EVENT_REQUEUED,
    OUTBOX_EVENT_REQUEUED,
    CAPTURE_ENTRY_CORRECTED,
    CAPTURE_ACCEPTED,
    PROVIDER_EVENT_CLOSED,
    SELLER_REGISTERED,
    ORDER_CREATED
}
