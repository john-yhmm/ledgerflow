package io.ledgerflow.payments;

/** In order of rank. A payment only ever moves to a later constant, so the order of this list is a business rule. */
enum PaymentStatus {
    PENDING,
    AUTHORIZED,
    FAILED,
    CAPTURED
}
