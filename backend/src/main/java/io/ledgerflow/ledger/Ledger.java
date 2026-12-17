package io.ledgerflow.ledger;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** What other modules may ask of the ledger. They say what happened; which accounts move is decided here. */
@Service
public class Ledger {

    private final Journal journal;
    private final Clock clock;

    Ledger(Journal journal, Clock clock) {
        this.journal = journal;
        this.clock = clock;
    }

    /**
     * Posts a capture as part of the caller's transaction, so that the payment and the books change together. Without a
     * transaction it refuses to run.
     *
     * <p>A second capture for the same payment fails on a unique constraint. Callers must prevent that; it is never a
     * normal duplicate that may be ignored.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void postPaymentCapture(PaymentCapture capture) {
        journal.append(JournalEntry.of(capture));
    }

    /**
     * Compares what is posted for a capture with what the posting rules say today. If they differ, the posted entry is
     * reversed and the correct one posted, as part of the caller's transaction.
     *
     * <p>The caller must hold a lock on the payment. Without it, the second of two simultaneous corrections fails on a
     * unique constraint.
     *
     * @return the id of the entry that was wrong, or nothing if the posted entry is already correct
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> correctPaymentCapture(PaymentCapture capture) {
        var correct = JournalEntry.of(capture);
        var history = journal.history(correct.postingType(), correct.sourceId());
        if (history.isEmpty() || history.getLast().entry().isReversal()) {
            throw new IllegalStateException("Payment " + capture.paymentId() + " has no current entry to correct");
        }
        var posted = history.getLast().entry();
        if (posted.recordsTheSameAs(correct)) {
            return Optional.empty();
        }
        posted.correctedBy(correct, clock.instant()).forEach(journal::append);
        return Optional.of(posted.id());
    }
}
