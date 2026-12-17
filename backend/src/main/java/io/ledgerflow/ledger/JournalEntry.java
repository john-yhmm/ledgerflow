package io.ledgerflow.ledger;

import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * An entry that is about to be posted. It does not check its own balance: the database does, for every writer, and a
 * second check here could only agree with it or hide a difference.
 *
 * @param revision position in the history of the fact: 1 is its first posting, 2 reverses that, 3 is the next posting
 */
record JournalEntry(
        UUID id,
        String postingType,
        UUID sourceId,
        int revision,
        Money total,
        Instant effectiveAt,
        LocalDate accountingDate,
        UUID correlationId,
        List<JournalLine> lines) {

    static final String PAYMENT_CAPTURE = "PAYMENT_CAPTURE";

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
                PAYMENT_CAPTURE,
                payment,
                1,
                capture.amount(),
                capture.capturedAt(),
                dayInTheBooks(capture.capturedAt()),
                capture.correlationId(),
                List.of(
                        new JournalLine(PROVIDER_RECEIVABLE, Side.DEBIT, amount, payment),
                        new JournalLine(ORDER_FUNDS_HELD, Side.CREDIT, amount, payment)));
    }

    /**
     * What has to be posted so that {@code correct} counts and this entry no longer does: the exact reversal, then the
     * correct entry.
     *
     * <p>Both count on the day of the correction, so that the books of a past day never change afterwards. Each has a
     * limit of its own: a reversal must not count before the entry that it reverses, and a posting must not count
     * before its event.
     */
    List<JournalEntry> correctedBy(JournalEntry correct, Instant now) {
        var today = dayInTheBooks(now);
        var reversal = new JournalEntry(
                UUID.randomUUID(),
                postingType,
                sourceId,
                revision + 1,
                total,
                now,
                later(today, accountingDate),
                correct.correlationId,
                lines.stream().map(JournalLine::mirrored).toList());
        var posting = new JournalEntry(
                correct.id,
                postingType,
                sourceId,
                revision + 2,
                correct.total,
                correct.effectiveAt,
                later(today, correct.accountingDate),
                correct.correlationId,
                correct.lines);
        return List.of(reversal, posting);
    }

    /**
     * The accounting day is left out. After a correction it is rightly a later one, and a wrong day alone cannot be
     * repaired, because a correction counts on the day it is made.
     */
    boolean recordsTheSameAs(JournalEntry other) {
        return total.equals(other.total)
                && effectiveAt.equals(other.effectiveAt)
                && inOneOrder(lines).equals(inOneOrder(other.lines));
    }

    boolean isReversal() {
        return revision % 2 == 0;
    }

    private static List<JournalLine> inOneOrder(List<JournalLine> lines) {
        return lines.stream()
                .sorted(Comparator.comparing(JournalLine::accountCode)
                        .thenComparing(JournalLine::side)
                        .thenComparing(JournalLine::amountMinor)
                        .thenComparing(JournalLine::paymentId))
                .toList();
    }

    private static LocalDate later(LocalDate one, LocalDate other) {
        return one.isAfter(other) ? one : other;
    }

    private static LocalDate dayInTheBooks(Instant time) {
        return LocalDate.ofInstant(time, BOOKS);
    }
}
