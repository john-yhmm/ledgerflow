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
    static final String UNMATCHED_CAPTURE = "UNMATCHED_CAPTURE";

    private static final ZoneId BOOKS = ZoneId.of("Asia/Bangkok");

    private static final String PROVIDER_RECEIVABLE = "1100";
    private static final String ORDER_FUNDS_HELD = "2100";
    private static final String UNMATCHED_RECEIPTS = "2900";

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
     * The provider owes us the money all the same, but nobody knows yet whom we hold it for. The lines name no payment,
     * also when the event did: if it could be trusted, the money would not be here.
     */
    static JournalEntry of(UnmatchedCapture capture) {
        var amount = capture.amount().minorUnits();
        return new JournalEntry(
                UUID.randomUUID(),
                UNMATCHED_CAPTURE,
                capture.id(),
                1,
                capture.amount(),
                capture.capturedAt(),
                dayInTheBooks(capture.capturedAt()),
                capture.correlationId(),
                List.of(
                        new JournalLine(PROVIDER_RECEIVABLE, Side.DEBIT, amount, null),
                        new JournalLine(UNMATCHED_RECEIPTS, Side.CREDIT, amount, null)));
    }

    /**
     * What has to be posted so that {@code correct} counts and this entry no longer does: the exact reversal, then the
     * correct entry.
     *
     * <p>Both count on the day of the correction, so that the books of a past day never change afterwards.
     */
    List<JournalEntry> correctedBy(JournalEntry correct, Instant now) {
        return List.of(reversedAt(now, correct.correlationId), correct.postedAt(now, revision + 2));
    }

    /** The exact opposite of this entry. It must not count before the entry that it reverses. */
    JournalEntry reversedAt(Instant now, UUID correlationId) {
        return new JournalEntry(
                UUID.randomUUID(),
                postingType,
                sourceId,
                revision + 1,
                total,
                now,
                later(dayInTheBooks(now), accountingDate),
                correlationId,
                lines.stream().map(JournalLine::mirrored).toList());
    }

    /** This entry, posted later than usual. It counts today, but never before its event. */
    JournalEntry postedAt(Instant now, int revision) {
        return new JournalEntry(
                id,
                postingType,
                sourceId,
                revision,
                total,
                effectiveAt,
                later(dayInTheBooks(now), accountingDate),
                correlationId,
                lines);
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
                        .thenComparing(JournalLine::paymentId, Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
    }

    private static LocalDate later(LocalDate one, LocalDate other) {
        return one.isAfter(other) ? one : other;
    }

    private static LocalDate dayInTheBooks(Instant time) {
        return LocalDate.ofInstant(time, BOOKS);
    }
}
