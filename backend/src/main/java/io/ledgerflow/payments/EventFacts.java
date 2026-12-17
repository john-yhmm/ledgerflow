package io.ledgerflow.payments;

import java.time.Instant;

/**
 * The parts of an event that an operator needs to see, as far as they could be read; null where they could not. Only
 * {@link EventReader} fills this in, with values that are safe to store whatever the provider sent.
 */
record EventFacts(String type, String paymentId, Long amountMinor, String currency, Instant occurredAt) {

    static final EventFacts NONE = new EventFacts(null, null, null, null, null);
}
