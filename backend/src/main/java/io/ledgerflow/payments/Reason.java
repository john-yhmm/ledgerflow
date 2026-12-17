package io.ledgerflow.payments;

/** Why an event was not applied. Stored by name and shown to the operator. */
enum Reason {
    // Ignored: nothing is wrong, and there is nothing to do.
    UNKNOWN_TYPE,
    NOTHING_NEW,
    FAILED_AFTER_CAPTURE,

    // Quarantined: the body cannot be used.
    UNREADABLE,
    TYPE_INVALID,
    PAYMENT_ID_INVALID,
    AMOUNT_INVALID,
    CURRENCY_INVALID,
    TIME_INVALID,
    TIME_IN_FUTURE,

    // Quarantined: the event is clear, but cannot be applied.
    AMOUNT_MISMATCH,
    DATABASE_REJECTED,
    ATTEMPTS_EXHAUSTED
}
