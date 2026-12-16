package io.ledgerflow.ledger;

import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.util.UUID;

/**
 * The fact that the provider captured a payment.
 *
 * @param capturedAt when it happened according to the provider, not when we heard about it
 */
public record PaymentCapture(UUID paymentId, Money amount, Instant capturedAt, UUID correlationId) {}
