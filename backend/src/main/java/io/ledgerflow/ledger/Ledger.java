package io.ledgerflow.ledger;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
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
     * Posts money that the provider reported and that cannot be matched, as part of the caller's transaction. Each
     * capture may be posted once, however many webhooks report it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void postUnmatchedCapture(UnmatchedCapture capture) {
        journal.append(JournalEntry.of(capture));
    }

    /**
     * Posts a capture whose money is or was in suspense: suspense entries that still count are reversed, and the capture
     * is posted like any other. All of it counts on the day this happens. If the capture counted on its own day, the
     * provider would owe us the money twice for the days in suspense.
     *
     * @param unmatched the ids of the unmatched captures that turned out to be this one. Empty if all of them were
     *     withdrawn before.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void postCaptureFromSuspense(PaymentCapture capture, List<UUID> unmatched) {
        var now = clock.instant();
        for (var id : unmatched) {
            reverseUnmatchedCapture(id, now, capture.correlationId());
        }
        journal.append(JournalEntry.of(capture).postedAt(now, 1));
    }

    /**
     * Takes money out of the books that the provider does not owe us after all, as part of the caller's transaction. It
     * counts on the day this happens: until then, the books said what we had been told.
     *
     * @param unmatched the id of the unmatched capture
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void withdrawUnmatchedCapture(UUID unmatched, UUID correlationId) {
        reverseUnmatchedCapture(unmatched, clock.instant(), correlationId);
    }

    private void reverseUnmatchedCapture(UUID id, Instant now, UUID correlationId) {
        journal.append(current(JournalEntry.UNMATCHED_CAPTURE, id).reversedAt(now, correlationId));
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
        var posted = current(correct.postingType(), correct.sourceId());
        if (posted.recordsTheSameAs(correct)) {
            return Optional.empty();
        }
        posted.correctedBy(correct, clock.instant()).forEach(journal::append);
        return Optional.of(posted.id());
    }

    private JournalEntry current(String postingType, UUID sourceId) {
        var history = journal.history(postingType, sourceId);
        if (history.isEmpty() || history.getLast().entry().isReversal()) {
            throw new IllegalStateException(postingType + " " + sourceId + " has no current entry");
        }
        return history.getLast().entry();
    }
}
