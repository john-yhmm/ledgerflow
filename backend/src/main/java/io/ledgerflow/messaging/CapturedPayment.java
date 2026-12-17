package io.ledgerflow.messaging;

import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.util.UUID;

/**
 * What the merchant is told about a capture.
 *
 * @param paymentVersion goes up with every change of the payment, so a receiver can recognise outdated news
 */
public record CapturedPayment(
        UUID paymentId,
        String orderReference,
        Money amount,
        Instant capturedAt,
        long paymentVersion,
        UUID correlationId) {}
