package io.ledgerflow.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PaymentCapturePostingTest {

    private static final UUID PAYMENT = UUID.randomUUID();
    private static final UUID CORRELATION = UUID.randomUUID();

    @Test
    void a_capture_moves_the_amount_from_order_funds_held_to_the_provider_receivable() {
        var entry = capturedAt(Instant.parse("2026-12-01T03:00:00Z"));

        assertThat(entry.lines())
                .containsExactly(
                        new JournalLine("1100", Side.DEBIT, 100_000, PAYMENT),
                        new JournalLine("2100", Side.CREDIT, 100_000, PAYMENT));
        assertThat(entry.postingType()).isEqualTo("PAYMENT_CAPTURE");
        assertThat(entry.sourceId()).isEqualTo(PAYMENT);
        assertThat(entry.correlationId()).isEqualTo(CORRELATION);
        assertThat(entry.total()).isEqualTo(Money.thb(100_000));
    }

    @ParameterizedTest
    @CsvSource({
        "2026-01-31T16:59:59Z, 2026-01-31", // 23:59:59 in Bangkok
        "2026-01-31T17:00:00Z, 2026-02-01", // midnight in Bangkok, still January in UTC
        "2026-12-31T17:00:00Z, 2027-01-01"
    })
    void the_accounting_date_is_the_day_in_bangkok(Instant capturedAt, LocalDate accountingDate) {
        assertThat(capturedAt(capturedAt).accountingDate()).isEqualTo(accountingDate);
    }

    private static JournalEntry capturedAt(Instant time) {
        return JournalEntry.of(new PaymentCapture(PAYMENT, Money.thb(100_000), time, CORRELATION));
    }
}
