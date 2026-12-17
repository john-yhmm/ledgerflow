package io.ledgerflow.ledger;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static io.ledgerflow.testing.Rejection.FOREIGN_KEY_VIOLATION;
import static io.ledgerflow.testing.Rejection.INSUFFICIENT_PRIVILEGE;
import static io.ledgerflow.testing.Rejection.RESTRICT_VIOLATION;
import static io.ledgerflow.testing.Rejection.UNIQUE_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What PostgreSQL itself accepts in the journal, whoever asks. Every statement here is followed by a real commit. */
class JournalConstraintsIT extends DatabaseTest {

    private static final Rejection UNBALANCED = new Rejection(CHECK_VIOLATION, "journal_entry_balanced");

    @FunctionalInterface
    interface Work {
        void on(JournalRows journal) throws SQLException;
    }

    @ParameterizedTest
    @EnumSource(names = {"APP", "OWNER"})
    void a_balanced_entry_is_accepted(Role role) throws SQLException {
        commit(role, journal -> journal.capture(100_000));

        expectCapturesWithoutPayments(100_000);
    }

    @ParameterizedTest(name = "{0}, as {1}")
    @MethodSource("unbalancedEntries")
    void an_unbalanced_entry_cannot_be_committed(String description, Role role, Work work) {
        assertThat(Rejection.of(() -> commit(role, work))).isEqualTo(UNBALANCED);
    }

    static Stream<Arguments> unbalancedEntries() {
        return asBothRoles(
                unbalanced("no lines", journal -> journal.entry(100_000)),
                unbalanced("no credit", journal -> journal.line(journal.entry(100_000), 1, "1100", "D", 100_000)),
                unbalanced("no debit", journal -> journal.line(journal.entry(100_000), 1, "2100", "C", 100_000)),
                unbalanced("credit too small", journal -> {
                    var entry = journal.entry(100_000);
                    journal.line(entry, 1, "1100", "D", 100_000);
                    journal.line(entry, 2, "2100", "C", 99_999);
                }),
                unbalanced("sides equal, but not the total", journal -> {
                    var entry = journal.entry(100_000);
                    journal.line(entry, 1, "1100", "D", 1_000);
                    journal.line(entry, 2, "2100", "C", 1_000);
                }),
                unbalanced("both lines on the debit side", journal -> {
                    var entry = journal.entry(100_000);
                    journal.line(entry, 1, "1100", "D", 50_000);
                    journal.line(entry, 2, "2100", "D", 50_000);
                }),
                unbalanced("a good entry together with a bad one", journal -> {
                    journal.capture(100_000);
                    journal.entry(5_000);
                }));
    }

    @ParameterizedTest
    @EnumSource(names = {"APP", "OWNER"})
    void lines_cannot_be_added_to_a_posted_entry(Role role) throws SQLException {
        var entry = new UUID[1];
        commit(role, journal -> entry[0] = journal.capture(100_000));
        expectCapturesWithoutPayments(100_000);

        assertThat(Rejection.of(() -> commit(role, journal -> journal.line(entry[0], 3, "1100", "D", 500))))
                .isEqualTo(UNBALANCED);
        // The two sides still agree with each other, but no longer with the total.
        assertThat(Rejection.of(() -> commit(role, journal -> {
                    journal.line(entry[0], 3, "1100", "D", 500);
                    journal.line(entry[0], 4, "2100", "C", 500);
                })))
                .isEqualTo(UNBALANCED);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void totals_must_be_above_zero(long total) {
        assertThat(Rejection.of(() -> commit(Role.APP, journal -> journal.entry(total))))
                .isEqualTo(new Rejection(CHECK_VIOLATION, "journal_entry_total_positive"));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void line_amounts_must_be_above_zero(long amount) {
        assertThat(Rejection.of(() ->
                        commit(Role.APP, journal -> journal.line(journal.entry(100_000), 1, "1100", "D", amount))))
                .isEqualTo(new Rejection(CHECK_VIOLATION, "journal_line_amount_positive"));
    }

    @Test
    void a_line_needs_a_known_side_and_account() {
        assertThat(Rejection.of(() ->
                        commit(Role.APP, journal -> journal.line(journal.entry(100_000), 1, "1100", "X", 100_000))))
                .isEqualTo(new Rejection(CHECK_VIOLATION, "journal_line_side_known"));
        assertThat(Rejection.of(() ->
                        commit(Role.APP, journal -> journal.line(journal.entry(100_000), 1, "9999", "D", 100_000))))
                .isEqualTo(new Rejection(FOREIGN_KEY_VIOLATION, "journal_line_account_code_fkey"));
    }

    @ParameterizedTest
    @CsvSource({
        "2025-12-31T23:59:59+07:00, 2025-12-31, journal_entry_within_books",
        "1970-01-01T00:00:00Z,      1970-01-01, journal_entry_within_books",
        "2026-12-02T00:00:00+07:00, 2026-12-01, journal_entry_not_backdated"
    })
    void the_date_is_inside_the_books_and_not_before_the_event(String effectiveAt, String date, String constraint) {
        assertThat(Rejection.of(() -> commit(Role.APP, journal -> journal.entry(effectiveAt, date))))
                .isEqualTo(new Rejection(CHECK_VIOLATION, constraint));
    }

    @ParameterizedTest
    @CsvSource({"2026-01-01T00:00:00+07:00, 2026-01-01", "2026-12-01T10:00:00+07:00, 2026-12-05"})
    void the_first_day_and_a_later_day_are_possible(String effectiveAt, String date) {
        // Reaches the balance check, so the dates themselves were accepted.
        assertThat(Rejection.of(() -> commit(Role.APP, journal -> journal.entry(effectiveAt, date))))
                .isEqualTo(UNBALANCED);
    }

    @Test
    void a_payment_has_at_most_one_capture_entry() throws SQLException {
        var payment = UUID.randomUUID();
        Work capture = journal -> {
            var entry = journal.entry(100_000, payment);
            journal.line(entry, 1, "1100", "D", 100_000);
            journal.line(entry, 2, "2100", "C", 100_000);
        };
        commit(Role.APP, capture);
        expectCapturesWithoutPayments(100_000);

        assertThat(Rejection.of(() -> commit(Role.APP, capture)))
                .isEqualTo(new Rejection(UNIQUE_VIOLATION, "journal_entry_one_per_fact"));
    }

    /** Valid statements: the superuser runs them all with the triggers switched off, in the last test of this class. */
    static Stream<String> changesToPostedRows() {
        return Stream.of(
                "UPDATE ledger.journal_entry SET total_minor = 1",
                "UPDATE ledger.journal_line SET amount_minor = 1",
                "UPDATE ledger.journal_line SET account_code = '2100' WHERE account_code = '1100'",
                "DELETE FROM ledger.journal_line",
                "DELETE FROM ledger.journal_entry",
                "TRUNCATE ledger.journal_line",
                "TRUNCATE ledger.journal_entry CASCADE",
                """
                INSERT INTO ledger.journal_line SELECT * FROM ledger.journal_line
                ON CONFLICT (entry_id, line_no) DO UPDATE SET amount_minor = 1""");
    }

    @ParameterizedTest
    @MethodSource("changesToPostedRows")
    void the_application_has_no_privilege_to_change_posted_rows(String change) throws SQLException {
        commit(Role.APP, journal -> journal.capture(100_000));
        expectCapturesWithoutPayments(100_000);

        assertThat(Rejection.of(() -> execute(Role.APP, change)).sqlState()).isEqualTo(INSUFFICIENT_PRIVILEGE);
    }

    @ParameterizedTest
    @MethodSource("changesToPostedRows")
    void triggers_stop_even_the_owner_from_changing_posted_rows(String change) throws SQLException {
        commit(Role.APP, journal -> journal.capture(100_000));
        expectCapturesWithoutPayments(100_000);

        assertThat(Rejection.of(() -> execute(Role.OWNER, change)))
                .isEqualTo(new Rejection(RESTRICT_VIOLATION, "journal_is_immutable"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // Would allow back-dating an entry.
                """
                INSERT INTO ledger.journal_entry (id, posting_type, source_id, currency, total_minor, effective_at,
                                                  accounting_date, correlation_id, posted_at)
                VALUES (gen_random_uuid(), 'PAYMENT_CAPTURE', gen_random_uuid(), 'THB', 1, now(), now(),
                        gen_random_uuid(), '2020-01-01')""",
                "INSERT INTO ledger.ledger_account VALUES ('9000', 'Mine', 'ASSET', 'THB')",
                "UPDATE ledger.ledger_account SET name = 'Mine'",
                "SET session_replication_role = replica",
                "ALTER TABLE ledger.journal_entry DISABLE TRIGGER ALL"
            })
    void the_application_cannot_work_around_the_rules(String statement) {
        assertThat(Rejection.of(() -> execute(Role.APP, statement)).sqlState()).isEqualTo(INSUFFICIENT_PRIVILEGE);
    }

    @ParameterizedTest
    @MethodSource("changesToPostedRows")
    void without_the_triggers_the_same_changes_would_work(String change) throws SQLException {
        commit(Role.APP, journal -> journal.capture(100_000));
        expectCapturesWithoutPayments(100_000);

        try (var superuser = TestDatabase.connect(Role.SUPERUSER);
                var command = superuser.createStatement()) {
            command.execute("SET session_replication_role = replica");
            superuser.setAutoCommit(false);
            command.execute(change);
            superuser.rollback();
        }
    }

    private static void commit(Role role, Work work) throws SQLException {
        try (var connection = TestDatabase.connect(role)) {
            connection.setAutoCommit(false);
            work.on(new JournalRows(connection));
            connection.commit();
        }
    }

    private static void execute(Role role, String statement) throws SQLException {
        try (Connection connection = TestDatabase.connect(role);
                var command = connection.createStatement()) {
            command.execute(statement);
        }
    }

    private record Case(String description, Work work) {}

    private static Case unbalanced(String description, Work work) {
        return new Case(description, work);
    }

    private static Stream<Arguments> asBothRoles(Case... cases) {
        return Stream.of(cases)
                .flatMap(unbalanced -> Stream.of(Role.APP, Role.OWNER)
                        .map(role -> Arguments.of(unbalanced.description(), role, unbalanced.work())));
    }
}
