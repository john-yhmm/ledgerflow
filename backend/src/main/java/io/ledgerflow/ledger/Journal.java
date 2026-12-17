package io.ledgerflow.ledger;

import io.ledgerflow.shared.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Appends entries to the journal. There is no update and no delete. */
@Component
class Journal {

    private static final String DEFERRED_CHECKS =
            "ledger.journal_entry_balanced, ledger.journal_line_balanced," + " ledger.journal_entry_reversal_is_mirror";

    record PostedEntry(JournalEntry entry, Instant postedAt) {}

    private final JdbcClient database;

    Journal(JdbcClient database) {
        this.database = database;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void append(JournalEntry entry) {
        database.sql("""
                        INSERT INTO ledger.journal_entry
                            (id, posting_type, source_id, revision, currency, total_minor, effective_at, accounting_date,
                             correlation_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(
                        entry.id(),
                        entry.postingType(),
                        entry.sourceId(),
                        entry.revision(),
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
        runDeferredChecksNow();
    }

    /** Everything posted for one business fact, the oldest first. One statement, so it shows one moment. */
    List<PostedEntry> history(String postingType, UUID sourceId) {
        return database.sql("""
                        SELECT e.id, e.revision, e.currency, e.total_minor, e.effective_at, e.accounting_date, e.posted_at,
                               e.correlation_id, l.account_code, l.side, l.amount_minor, l.payment_id
                        FROM ledger.journal_entry e JOIN ledger.journal_line l ON l.entry_id = e.id
                        WHERE e.posting_type = ? AND e.source_id = ?
                        ORDER BY e.revision, l.line_no""").params(postingType, sourceId).query((ResultSet rows) -> {
            var entries = new ArrayList<PostedEntry>();
            while (rows.next()) {
                var line = new JournalLine(
                        rows.getString("account_code"),
                        Side.ofCode(rows.getString("side")),
                        rows.getLong("amount_minor"),
                        rows.getObject("payment_id", UUID.class));
                if (entries.size() < rows.getInt("revision")) {
                    entries.add(entryWithoutLines(rows, postingType, sourceId));
                }
                entries.getLast().entry().lines().add(line);
            }
            return entries;
        });
    }

    private static PostedEntry entryWithoutLines(ResultSet row, String postingType, UUID sourceId) throws SQLException {
        return new PostedEntry(
                new JournalEntry(
                        row.getObject("id", UUID.class),
                        postingType,
                        sourceId,
                        row.getInt("revision"),
                        new Money(row.getLong("total_minor"), Currency.getInstance(row.getString("currency"))),
                        row.getObject("effective_at", OffsetDateTime.class).toInstant(),
                        row.getObject("accounting_date", LocalDate.class),
                        row.getObject("correlation_id", UUID.class),
                        new ArrayList<>()),
                row.getObject("posted_at", OffsetDateTime.class).toInstant());
    }

    /**
     * Runs the deferred checks here, so that a mistake is reported with the stack trace of the posting that
     * caused it. Afterwards they are deferred again, because the next entry in this transaction also needs several
     * statements. The checks at commit stay in place for every row inserted later.
     */
    private void runDeferredChecksNow() {
        database.sql("SET CONSTRAINTS " + DEFERRED_CHECKS + " IMMEDIATE").update();
        database.sql("SET CONSTRAINTS " + DEFERRED_CHECKS + " DEFERRED").update();
    }
}
