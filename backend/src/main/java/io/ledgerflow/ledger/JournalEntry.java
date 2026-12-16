package io.ledgerflow.ledger;

import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * An entry that is about to be posted. It does not check its own balance: the database does, for every writer, and a
 * second check here could only agree with it or hide a difference.
 */
record JournalEntry(
        UUID id,
        String postingType,
        UUID sourceId,
        Money total,
        Instant effectiveAt,
        LocalDate accountingDate,
        UUID correlationId,
        List<JournalLine> lines) {

    private static final ZoneId BOOKS = ZoneId.of("Asia/Bangkok");

    private static final String PROVIDER_RECEIVABLE = "1100";
    private static final String ORDER_FUNDS_HELD = "2100";

    /**
     * The provider owes us the captured amount, and we hold it for an order that is not fulfilled yet. Commission and
     * fees are not proven by a capture, so they are not part of it: see ADR 0005.
     */
    static JournalEntry of(PaymentCapture capture) {
        var payment = capture.paymentId();
        var amount = capture.amount().minorUnits();
        return new JournalEntry(
                UUID.randomUUID(),
                "PAYMENT_CAPTURE",
                payment,
                capture.amount(),
                capture.capturedAt(),
                LocalDate.ofInstant(capture.capturedAt(), BOOKS),
                capture.correlationId(),
                List.of(
                        new JournalLine(PROVIDER_RECEIVABLE, Side.DEBIT, amount, payment),
                        new JournalLine(ORDER_FUNDS_HELD, Side.CREDIT, amount, payment)));
    }
}
