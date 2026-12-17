package io.ledgerflow.ledger;

import java.util.UUID;

record JournalLine(String accountCode, Side side, long amountMinor, UUID paymentId) {

    JournalLine mirrored() {
        return new JournalLine(accountCode, side.opposite(), amountMinor, paymentId);
    }
}
