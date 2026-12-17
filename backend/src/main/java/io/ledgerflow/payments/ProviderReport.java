package io.ledgerflow.payments;

import io.ledgerflow.shared.Money;
import java.time.Instant;

/** What the provider says happened to a payment. */
sealed interface ProviderReport {

    record Authorized() implements ProviderReport {}

    /** One attempt failed. The customer may try again, so this is not the end of the payment. */
    record Failed() implements ProviderReport {}

    /** @param at when the money was taken. The same capture reported twice has the same time. */
    record Captured(Money amount, Instant at) implements ProviderReport {}
}
