package io.ledgerflow.ledger;

import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.util.UUID;

/**
 * The fact that the provider captured money which belongs to no payment we know of, as far as we can tell.
 *
 * @param id identifies the capture, not the webhook that reported it
 * @param capturedAt when it happened according to the provider, or when we heard about it if that is unknown
 */
public record UnmatchedCapture(UUID id, Money amount, Instant capturedAt, UUID correlationId) {}
