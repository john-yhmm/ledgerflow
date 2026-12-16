package io.ledgerflow.payments;

import io.ledgerflow.shared.Money;

/** What the provider says happened to a payment. */
sealed interface ProviderReport {

    record Authorized() implements ProviderReport {}

    /** One attempt failed. The customer may try again, so this is not the end of the payment. */
    record Failed() implements ProviderReport {}

    record Captured(Money amount) implements ProviderReport {}
}
