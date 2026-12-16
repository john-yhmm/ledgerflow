package io.ledgerflow.ledger;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** What other modules may ask of the ledger. They say what happened; which accounts move is decided here. */
@Service
public class Ledger {

    private final Journal journal;

    Ledger(Journal journal) {
        this.journal = journal;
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
}
