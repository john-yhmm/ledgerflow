package io.ledgerflow.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class EntryCorrectionTest {

    private static final UUID PAYMENT = UUID.randomUUID();
    private static final UUID CORRECTION = UUID.randomUUID();
    private static final Instant CAPTURED_AT = Instant.parse("2026-12-01T03:00:00Z");
    private static final Instant NOW = Instant.parse("2026-12-17T05:00:00Z");

    @Test
    void the_reversal_exchanges_the_sides_and_changes_nothing_else() {
        var wrong = wrongEntry(LocalDate.parse("2026-12-01"));

        var reversal = wrong.correctedBy(correctEntry(), NOW).getFirst();

        assertThat(reversal.lines())
                .containsExactly(
                        new JournalLine("2100", Side.CREDIT, 100_000, PAYMENT),
                        new JournalLine("1100", Side.DEBIT, 100_000, PAYMENT));
        assertThat(reversal.revision()).isEqualTo(2);
        assertThat(reversal.id()).isNotEqualTo(wrong.id());
        assertThat(reversal.sourceId()).isEqualTo(PAYMENT);
        assertThat(reversal.total()).isEqualTo(Money.thb(100_000));
        assertThat(reversal.correlationId()).isEqualTo(CORRECTION);
        assertThat(reversal.effectiveAt()).as("a reversal happens now").isEqualTo(NOW);
    }

    @Test
    void the_new_entry_keeps_the_time_of_the_capture() {
        var posted = wrongEntry(LocalDate.parse("2026-12-01"))
                .correctedBy(correctEntry(), NOW)
                .getLast();

        assertThat(posted.lines()).isEqualTo(correctEntry().lines());
        assertThat(posted.revision()).isEqualTo(3);
        assertThat(posted.effectiveAt()).isEqualTo(CAPTURED_AT);
    }

    /** Both count on the same day. Otherwise the trial balance of the days between them would be wrong. */
    @ParameterizedTest
    @CsvSource({
        "2026-12-01, 2026-12-17T16:59:59Z, 2026-12-17", // 23:59:59 in Bangkok
        "2026-12-01, 2026-12-17T17:00:00Z, 2026-12-18", // midnight in Bangkok, still the 17th in UTC
        "2026-12-18, 2026-12-17T16:59:59Z, 2026-12-18" // the provider's clock was ahead of ours around midnight
    })
    void both_entries_count_on_the_day_of_the_correction(LocalDate original, Instant now, LocalDate expected) {
        assertThat(wrongEntry(original).correctedBy(correctEntry(), now))
                .extracting(JournalEntry::accountingDate)
                .containsExactly(expected, expected);
    }

    /** The wrong entry may have carried a time that was too early, so its day is no safe lower limit. */
    @Test
    void the_new_entry_never_counts_before_the_day_of_the_capture() {
        var capturedTomorrow =
                new PaymentCapture(PAYMENT, Money.thb(100_000), Instant.parse("2026-12-17T17:02:00Z"), CORRECTION);

        assertThat(wrongEntry(LocalDate.parse("2026-12-01"))
                        .correctedBy(JournalEntry.of(capturedTomorrow), Instant.parse("2026-12-17T16:59:00Z")))
                .extracting(JournalEntry::accountingDate)
                .containsExactly(LocalDate.parse("2026-12-18"), LocalDate.parse("2026-12-18"));
    }

    /** Lines carry no currency, so equal lines are not enough. */
    @Test
    void the_same_number_in_another_currency_is_a_difference() {
        var dollars =
                new PaymentCapture(PAYMENT, new Money(100_000, Currency.getInstance("USD")), CAPTURED_AT, CORRECTION);

        assertThat(correctEntry().recordsTheSameAs(correctEntry())).isTrue();
        assertThat(JournalEntry.of(dollars).recordsTheSameAs(correctEntry())).isFalse();
    }

    private static JournalEntry correctEntry() {
        return JournalEntry.of(new PaymentCapture(PAYMENT, Money.thb(100_000), CAPTURED_AT, CORRECTION));
    }

    private static JournalEntry wrongEntry(LocalDate accountingDate) {
        return new JournalEntry(
                UUID.randomUUID(),
                "PAYMENT_CAPTURE",
                PAYMENT,
                1,
                Money.thb(100_000),
                CAPTURED_AT,
                accountingDate,
                UUID.randomUUID(),
                List.of(
                        new JournalLine("2100", Side.DEBIT, 100_000, PAYMENT),
                        new JournalLine("1100", Side.CREDIT, 100_000, PAYMENT)));
    }
}
