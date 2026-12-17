package io.ledgerflow.ledger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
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
        return entry(total, payment, 1);
    }

    UUID entry(long total, UUID payment, int revision) throws SQLException {
        return entry(total, payment, revision, "THB");
    }

    /** The first posting counts on the day of the event, corrections on the day they are made. */
    UUID entry(long total, UUID payment, int revision, String currency) throws SQLException {
        return entry(
                total,
                payment,
                revision,
                currency,
                revision == 1 ? LocalDate.parse("2026-12-01") : LocalDate.now(ZoneId.of("Asia/Bangkok")));
    }

    UUID entry(long total, UUID payment, int revision, String currency, LocalDate day) throws SQLException {
        var id = UUID.randomUUID();
        try (var insert = connection.prepareStatement("""
                INSERT INTO ledger.journal_entry
                    (id, posting_type, source_id, currency, total_minor, effective_at, accounting_date, correlation_id,
                     revision)
                VALUES (?, 'PAYMENT_CAPTURE', ?, ?, ?, '2026-12-01T10:00:00+07:00', ?, ?, ?)
                """)) {
            insert.setObject(1, id);
            insert.setObject(2, payment);
            insert.setString(3, currency);
            insert.setLong(4, total);
            insert.setObject(5, day);
            insert.setObject(6, UUID.randomUUID());
            insert.setInt(7, revision);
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

    void lineForAnotherPayment(UUID entry, int number, String account, String side, long amount) throws SQLException {
        line(entry, number, account, side, amount, UUID.randomUUID());
    }

    void lineWithoutPayment(UUID entry, int number, String account, String side, long amount) throws SQLException {
        line(entry, number, account, side, amount, null);
    }

    private void line(UUID entry, int number, String account, String side, long amount, UUID payment)
            throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO ledger.journal_line (entry_id, line_no, account_code, side, amount_minor, payment_id)
                VALUES (?, ?, ?, ?, ?, ?)""")) {
            insert.setObject(6, payment);
            insert.setObject(1, entry);
            insert.setInt(2, number);
            insert.setString(3, account);
            insert.setString(4, side);
            insert.setLong(5, amount);
            insert.executeUpdate();
        }
    }

    /** A correct entry for money that could not be matched. */
    UUID suspense(long amount) throws SQLException {
        var entry = UUID.randomUUID();
        try (var insert = connection.prepareStatement("""
                INSERT INTO ledger.journal_entry
                    (id, posting_type, source_id, currency, total_minor, effective_at, accounting_date, correlation_id)
                VALUES (?, 'UNMATCHED_CAPTURE', gen_random_uuid(), 'THB', ?, '2026-12-01T10:00:00+07:00', '2026-12-01',
                        gen_random_uuid())""")) {
            insert.setObject(1, entry);
            insert.setLong(2, amount);
            insert.executeUpdate();
        }
        lineWithoutPayment(entry, 1, "1100", "D", amount);
        lineWithoutPayment(entry, 2, "2900", "C", amount);
        return entry;
    }

    /** A correct capture entry. */
    UUID capture(long amount) throws SQLException {
        return capture(amount, UUID.randomUUID(), 1);
    }

    UUID capture(long amount, UUID payment, int revision) throws SQLException {
        var entry = entry(amount, payment, revision);
        line(entry, 1, "1100", "D", amount);
        line(entry, 2, "2100", "C", amount);
        return entry;
    }

    UUID captureOn(LocalDate day, UUID payment, int revision) throws SQLException {
        var entry = entry(100_000, payment, revision, "THB", day);
        line(entry, 1, "1100", "D", 100_000);
        line(entry, 2, "2100", "C", 100_000);
        return entry;
    }

    /** The exact opposite of {@link #captureOn}. */
    UUID reversalOn(LocalDate day, UUID payment, int revision) throws SQLException {
        var entry = entry(100_000, payment, revision, "THB", day);
        line(entry, 1, "1100", "C", 100_000);
        line(entry, 2, "2100", "D", 100_000);
        return entry;
    }

    /** The exact opposite of {@link #capture}. */
    UUID reversal(long amount, UUID payment, int revision) throws SQLException {
        var entry = entry(amount, payment, revision);
        line(entry, 1, "1100", "C", amount);
        line(entry, 2, "2100", "D", amount);
        return entry;
    }

    void checkReversalsNow() throws SQLException {
        try (var command = connection.createStatement()) {
            command.execute("SET CONSTRAINTS ledger.journal_entry_reversal_is_mirror IMMEDIATE");
        }
    }
}
