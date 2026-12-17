package io.ledgerflow.ledger;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** Writes journal rows with plain SQL, so that tests can store what the application would never write. */
final class JournalRows {

    private final Connection connection;

    JournalRows(Connection connection) {
        this.connection = connection;
    }

    UUID entry(long total) throws SQLException {
        return entry(total, UUID.randomUUID());
    }

    UUID entry(long total, UUID payment) throws SQLException {
        var id = UUID.randomUUID();
        try (var insert = connection.prepareStatement("""
                INSERT INTO ledger.journal_entry
                    (id, posting_type, source_id, currency, total_minor, effective_at, accounting_date, correlation_id)
                VALUES (?, 'PAYMENT_CAPTURE', ?, 'THB', ?, '2026-12-01T10:00:00+07:00', '2026-12-01', ?)
                """)) {
            insert.setObject(1, id);
            insert.setObject(2, payment);
            insert.setLong(3, total);
            insert.setObject(4, UUID.randomUUID());
            insert.executeUpdate();
        }
        return id;
    }

    void entry(String effectiveAt, String accountingDate) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO ledger.journal_entry
                    (id, posting_type, source_id, currency, total_minor, effective_at, accounting_date, correlation_id)
                VALUES (gen_random_uuid(), 'PAYMENT_CAPTURE', gen_random_uuid(), 'THB', 1, ?::timestamptz, ?::date,
                        gen_random_uuid())""")) {
            insert.setString(1, effectiveAt);
            insert.setString(2, accountingDate);
            insert.executeUpdate();
        }
    }

    void line(UUID entry, int number, String account, String side, long amount) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO ledger.journal_line (entry_id, line_no, account_code, side, amount_minor, payment_id)
                SELECT id, ?, ?, ?, ?, source_id FROM ledger.journal_entry WHERE id = ?
                """)) {
            insert.setInt(1, number);
            insert.setString(2, account);
            insert.setString(3, side);
            insert.setLong(4, amount);
            insert.setObject(5, entry);
            insert.executeUpdate();
        }
    }

    /** A correct capture entry. */
    UUID capture(long amount) throws SQLException {
        var entry = entry(amount);
        line(entry, 1, "1100", "D", amount);
        line(entry, 2, "2100", "C", amount);
        return entry;
    }
}
