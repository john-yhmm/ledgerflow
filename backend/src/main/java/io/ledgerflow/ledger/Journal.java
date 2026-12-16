package io.ledgerflow.ledger;

import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Appends entries to the journal. There is no update and no delete. */
@Component
class Journal {

    private static final String BALANCE_CHECKS = "ledger.journal_entry_balanced, ledger.journal_line_balanced";

    private final JdbcClient database;

    Journal(JdbcClient database) {
        this.database = database;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void append(JournalEntry entry) {
        database.sql("""
                        INSERT INTO ledger.journal_entry
                            (id, posting_type, source_id, currency, total_minor, effective_at, accounting_date,
                             correlation_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(
                        entry.id(),
                        entry.postingType(),
                        entry.sourceId(),
                        entry.total().currency().getCurrencyCode(),
                        entry.total().minorUnits(),
                        entry.effectiveAt().atOffset(ZoneOffset.UTC),
                        entry.accountingDate(),
                        entry.correlationId())
                .update();
        var number = 1;
        for (var line : entry.lines()) {
            database.sql("""
                            INSERT INTO ledger.journal_line
                                (entry_id, line_no, account_code, side, amount_minor, payment_id)
                            VALUES (?, ?, ?, ?, ?, ?)""")
                    .params(
                            entry.id(),
                            number++,
                            line.accountCode(),
                            line.side().code(),
                            line.amountMinor(),
                            line.paymentId())
                    .update();
        }
        checkBalanceNow();
    }

    /**
     * Runs the deferred balance check here, so that a mistake is reported with the stack trace of the posting that
     * caused it. Afterwards the check is deferred again, because the next entry in this transaction also needs several
     * statements. The check at commit stays in place for every row inserted later.
     */
    private void checkBalanceNow() {
        database.sql("SET CONSTRAINTS " + BALANCE_CHECKS + " IMMEDIATE").update();
        database.sql("SET CONSTRAINTS " + BALANCE_CHECKS + " DEFERRED").update();
    }
}
