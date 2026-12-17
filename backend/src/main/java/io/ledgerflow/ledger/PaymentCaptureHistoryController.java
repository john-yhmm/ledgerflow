package io.ledgerflow.ledger;

import io.ledgerflow.ledger.Journal.PostedEntry;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Shows what was posted for a payment, including entries that were wrong and their reversals. */
@RestController
class PaymentCaptureHistoryController {

    /** @param entries the oldest first. If the last one is a posting, it counts; those before it cancel each
     *     other out. If it is a reversal, nothing counts. */
    record History(UUID paymentId, List<Entry> entries) {}

    record Entry(
            UUID id,
            int revision,
            boolean reversal,
            String currency,
            long totalMinor,
            Instant effectiveAt,
            LocalDate accountingDate,
            Instant postedAt,
            UUID correlationId,
            List<Line> lines) {

        static Entry of(PostedEntry posted) {
            var entry = posted.entry();
            return new Entry(
                    entry.id(),
                    entry.revision(),
                    entry.isReversal(),
                    entry.total().currency().getCurrencyCode(),
                    entry.total().minorUnits(),
                    entry.effectiveAt(),
                    entry.accountingDate(),
                    posted.postedAt(),
                    entry.correlationId(),
                    entry.lines().stream()
                            .map(line ->
                                    new Line(line.accountCode(), line.side(), line.amountMinor(), line.paymentId()))
                            .toList());
        }
    }

    record Line(String accountCode, Side side, long amountMinor, UUID paymentId) {}

    private final Journal journal;

    PaymentCaptureHistoryController(Journal journal) {
        this.journal = journal;
    }

    @GetMapping(path = "/api/v1/ledger/payment-captures/{paymentId}", produces = MediaType.APPLICATION_JSON_VALUE)
    History history(@PathVariable UUID paymentId) {
        var entries = journal.history(JournalEntry.PAYMENT_CAPTURE, paymentId);
        if (entries.isEmpty()) {
            var problem =
                    ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Nothing was posted for such a payment.");
            problem.setProperty("code", "ENTRY_NOT_FOUND");
            throw new ErrorResponseException(HttpStatus.NOT_FOUND, problem, null);
        }
        return new History(paymentId, entries.stream().map(Entry::of).toList());
    }
}
