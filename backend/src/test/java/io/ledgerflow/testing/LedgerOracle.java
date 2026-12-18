package io.ledgerflow.testing;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Checks the stored ledger with its own SQL and without application code. The expected captures are literal numbers from
 * the test: the other checks compare the system with itself, so a system that does nothing would pass them.
 */
public final class LedgerOracle {

    private static final String UNBALANCED_ENTRIES = """
            SELECT e.id::text
            FROM ledger.journal_entry e LEFT JOIN ledger.journal_line l ON l.entry_id = e.id
            GROUP BY e.id, e.total_minor
            HAVING coalesce(sum(CASE l.side WHEN 'D' THEN l.amount_minor END), 0) <> e.total_minor
                OR coalesce(sum(CASE l.side WHEN 'C' THEN l.amount_minor END), 0) <> e.total_minor
            """;

    /**
     * The entries that count: odd revisions that nothing has reversed. Entries before them were wrong, and are undone by
     * their reversals.
     */
    private static final String CURRENT_ENTRIES = """
            (SELECT * FROM ledger.journal_entry entry
             WHERE entry.posting_type = '%s' AND entry.revision %% 2 = 1
               AND NOT EXISTS (SELECT FROM ledger.journal_entry later
                               WHERE later.posting_type = entry.posting_type AND later.source_id = entry.source_id
                                 AND later.revision > entry.revision))""";

    private static final String CURRENT_CAPTURES = CURRENT_ENTRIES.formatted("PAYMENT_CAPTURE");
    private static final String CURRENT_SUSPENSE = CURRENT_ENTRIES.formatted("UNMATCHED_CAPTURE");

    private static final String CAPTURES_WITH_WRONG_LINES = """
            SELECT e.id::text
            FROM %s e LEFT JOIN ledger.journal_line l ON l.entry_id = e.id
            GROUP BY e.id, e.source_id
            HAVING array_agg(l.account_code || l.side ORDER BY l.account_code) <> ARRAY['1100D', '2100C']
                OR bool_or(l.payment_id IS DISTINCT FROM e.source_id)
            """.formatted(CURRENT_CAPTURES);

    /** Suspense names no payment: which one the money belongs to is exactly what nobody knows. */
    private static final String SUSPENSE_WITH_WRONG_LINES = """
            SELECT e.id::text
            FROM %s e LEFT JOIN ledger.journal_line l ON l.entry_id = e.id
            GROUP BY e.id
            HAVING array_agg(l.account_code || l.side ORDER BY l.account_code) <> ARRAY['1100D', '2900C']
                OR bool_or(l.payment_id IS NOT NULL)
            """.formatted(CURRENT_SUSPENSE);

    /** What the payments module believes to be in suspense, and what the books say. */
    private static final String SUSPENSE_THAT_DISAGREES = """
            SELECT coalesce(u.id, e.source_id)::text
            FROM (SELECT * FROM payments.unmatched_capture WHERE released_at IS NULL) u
            FULL JOIN %s e ON e.source_id = u.id
            WHERE u.id IS NULL OR e.id IS NULL OR u.amount_minor <> e.total_minor OR u.currency <> e.currency
            """.formatted(CURRENT_SUSPENSE);

    private static final String REPORTS_THIS_CAPTURE = """
            e.event_type = 'payment.captured'
            AND (u.unreadable_in_event = e.id
                 OR (u.provider = e.provider AND u.provider_payment_id = e.provider_payment_id
                     AND u.occurred_at IS NOT DISTINCT FROM e.occurred_at
                     AND u.amount_minor = e.reported_amount_minor AND u.currency = e.reported_currency))""";

    /** Money in suspense that no open event points to would stay there for ever, and nobody would be asked about it. */
    private static final String SUSPENSE_NOBODY_IS_ASKED_ABOUT = """
            SELECT u.id::text FROM payments.unmatched_capture u
            WHERE u.released_at IS NULL AND NOT EXISTS (
                SELECT FROM payments.provider_event e WHERE e.status IN ('RECEIVED', 'QUARANTINED') AND %s)
            """.formatted(REPORTS_THIS_CAPTURE);

    /** Money leaves suspense for two reasons only: its payment was captured, or an operator closed its event. */
    private static final String RELEASED_WITHOUT_A_REASON = """
            SELECT u.id::text FROM payments.unmatched_capture u
            WHERE u.released_at IS NOT NULL
              AND NOT EXISTS (
                SELECT FROM payments.payment p
                WHERE p.status = 'CAPTURED' AND p.provider = u.provider AND p.provider_payment_id = u.provider_payment_id
                  AND p.captured_amount_minor = u.amount_minor AND p.currency = u.currency
                  AND (u.occurred_at IS NULL OR u.occurred_at = p.captured_at))
              AND NOT EXISTS (
                SELECT FROM payments.provider_event e JOIN audit.operator_action a ON a.subject_id = e.id
                WHERE e.status = 'CLOSED' AND a.action = 'PROVIDER_EVENT_CLOSED' AND %s)
            """.formatted(REPORTS_THIS_CAPTURE);

    private static final String SUSPENSE_AMOUNTS = """
            SELECT e.total_minor::text FROM %s e ORDER BY e.total_minor
            """.formatted(CURRENT_SUSPENSE);

    private static final String RELEASES =
            "SELECT id::text FROM ledger.journal_entry WHERE posting_type = 'UNMATCHED_CAPTURE' AND revision % 2 = 0";

    /** Revisions count 1, 2, 3 without a gap, so every entry after the first one answers the one before it. */
    private static final String HISTORIES_WITH_GAPS = """
            SELECT source_id::text FROM ledger.journal_entry GROUP BY posting_type, source_id
            HAVING min(revision) <> 1 OR max(revision) <> count(*) OR count(DISTINCT revision) <> count(*)
            """;

    /** An entry and its reversal together move nothing, whatever account, payment or currency is looked at. */
    private static final String REVERSALS_THAT_LEAVE_SOMETHING = """
            SELECT e.source_id || ' ' || l.account_code
            FROM ledger.journal_entry e JOIN ledger.journal_line l ON l.entry_id = e.id
            WHERE EXISTS (SELECT FROM ledger.journal_entry reversal
                          WHERE reversal.posting_type = e.posting_type AND reversal.source_id = e.source_id
                            AND reversal.revision = e.revision + e.revision % 2 AND reversal.revision % 2 = 0)
            GROUP BY e.source_id, (e.revision + 1) / 2, e.currency, l.account_code, l.payment_id
            HAVING sum(CASE l.side WHEN 'D' THEN l.amount_minor ELSE -l.amount_minor END) <> 0
            """;

    private static final String CORRECTIONS =
            "SELECT id::text FROM ledger.journal_entry WHERE posting_type = 'PAYMENT_CAPTURE' AND revision % 2 = 0";

    private static final String CAPTURED_AMOUNTS = """
            SELECT e.total_minor::text FROM %s e ORDER BY e.total_minor
            """.formatted(CURRENT_CAPTURES);

    private static final String BALANCES = """
            SELECT a.code || '=' || coalesce(sum(CASE l.side WHEN 'D' THEN l.amount_minor ELSE -l.amount_minor END), 0)
            FROM ledger.ledger_account a LEFT JOIN ledger.journal_line l ON l.account_code = a.code
            GROUP BY a.code ORDER BY a.code
            """;

    /** Payment, journal entry and outbox event must tell the same story, or one of them was saved alone. */
    private static final String PAYMENTS_THAT_DISAGREE = """
            SELECT coalesce(p.id, e.source_id, o.subject_id)::text
            FROM (SELECT * FROM payments.payment WHERE status = 'CAPTURED') p
            FULL JOIN %s e ON e.source_id = p.id
            FULL JOIN messaging.outbox_event o ON o.subject_id = coalesce(p.id, e.source_id)
            WHERE p.id IS NULL OR e.id IS NULL OR o.id IS NULL
                OR e.total_minor <> p.captured_amount_minor OR e.currency <> p.currency
                OR e.effective_at IS DISTINCT FROM p.captured_at
                -- The day it happened. Money that is or was in suspense changes accounts on the day it is matched.
                OR (e.revision = 1 AND NOT CASE
                    WHEN EXISTS (SELECT FROM ledger.journal_entry release
                                 WHERE release.posting_type = 'UNMATCHED_CAPTURE' AND release.revision %% 2 = 0
                                   AND release.correlation_id = e.correlation_id)
                    THEN e.accounting_date = (
                        SELECT max(release.accounting_date) FROM ledger.journal_entry release
                        WHERE release.posting_type = 'UNMATCHED_CAPTURE' AND release.revision %% 2 = 0
                          AND release.correlation_id = e.correlation_id)
                    -- It left suspense earlier, because it was closed. The day comes from the application's clock, a
                    -- moment after the database's posted time, so around midnight it may be the next day.
                    WHEN EXISTS (SELECT FROM payments.unmatched_capture u
                                 WHERE u.provider = p.provider AND u.provider_payment_id = p.provider_payment_id
                                   AND u.amount_minor = p.captured_amount_minor AND u.currency = p.currency
                                   AND (u.occurred_at IS NULL OR u.occurred_at = p.captured_at))
                    THEN e.accounting_date - (e.posted_at AT TIME ZONE 'Asia/Bangkok')::date IN (0, 1)
                    ELSE e.accounting_date = (p.captured_at AT TIME ZONE 'Asia/Bangkok')::date
                    END)
                OR (o.payload::jsonb #>> '{data,amountMinor}')::bigint IS DISTINCT FROM p.captured_amount_minor
                OR (o.payload::jsonb #>> '{data,paymentVersion}')::bigint IS DISTINCT FROM p.version
                OR (o.payload::jsonb ->> 'timestamp')::timestamptz IS DISTINCT FROM p.captured_at
                -- Another amount than the registered one only if an operator accepted exactly this one.
                OR (p.captured_amount_minor <> p.amount_minor AND NOT EXISTS (
                        SELECT FROM audit.operator_action a JOIN payments.provider_event r ON r.id = a.subject_id
                        WHERE a.action = 'CAPTURE_ACCEPTED' AND r.provider = p.provider
                          AND r.provider_payment_id = p.provider_payment_id AND r.occurred_at = p.captured_at
                          AND r.reported_amount_minor = p.captured_amount_minor))
            UNION ALL
            SELECT subject_id::text FROM messaging.outbox_event GROUP BY type, subject_id HAVING count(*) > 1
            """.formatted(CURRENT_CAPTURES);

    private LedgerOracle() {}

    public static void checkPayments(Connection superuser) throws SQLException {
        assertThat(select(superuser, PAYMENTS_THAT_DISAGREE))
                .as("payments that are not CAPTURED with exactly one matching entry and outbox event")
                .isEmpty();
    }

    /** A test that does not expect corrections expects none. Otherwise a needless one would go unnoticed. */
    public static void checkCorrections(Connection superuser, int expected) throws SQLException {
        assertThat(select(superuser, CORRECTIONS))
                .as("reversals in the journal")
                .hasSize(expected);
    }

    /** How often money left suspense. Like corrections, nothing is expected unless the test says so. */
    public static void checkReleases(Connection superuser, int expected) throws SQLException {
        assertThat(select(superuser, RELEASES))
                .as("releases from suspense in the journal")
                .hasSize(expected);
    }

    /** For a ledger with nothing in suspense. */
    public static void check(Connection superuser, long... expectedCaptures) throws SQLException {
        check(superuser, expectedCaptures, new long[0]);
    }

    public static void check(Connection superuser, long[] expectedCaptures, long[] expectedSuspense)
            throws SQLException {
        assertThat(select(superuser, UNBALANCED_ENTRIES))
                .as("unbalanced journal entries")
                .isEmpty();
        assertThat(select(superuser, HISTORIES_WITH_GAPS))
                .as("facts whose entries are not numbered 1, 2, 3")
                .isEmpty();
        assertThat(select(superuser, REVERSALS_THAT_LEAVE_SOMETHING))
                .as("accounts on which an entry and its reversal do not cancel out")
                .isEmpty();
        assertThat(select(superuser, CAPTURES_WITH_WRONG_LINES))
                .as("capture entries that are not 1100 debit, 2100 credit for their payment")
                .isEmpty();
        assertThat(select(superuser, SUSPENSE_WITH_WRONG_LINES))
                .as("suspense entries that are not 1100 debit, 2900 credit without a payment")
                .isEmpty();
        assertThat(select(superuser, CAPTURED_AMOUNTS))
                .as("captured amounts in the journal")
                .isEqualTo(texts(expectedCaptures));
        assertThat(select(superuser, SUSPENSE_AMOUNTS))
                .as("amounts in suspense")
                .isEqualTo(texts(expectedSuspense));
        var captured = sum(expectedCaptures);
        var suspense = sum(expectedSuspense);
        assertThat(select(superuser, BALANCES))
                .as("account balances, debit minus credit")
                .containsExactly(
                        "1100=" + captured.add(suspense), "2100=" + captured.negate(), "2900=" + suspense.negate());
    }

    /** Only where the payments module wrote the entries. Tests of the ledger alone have no rows there. */
    public static void checkSuspense(Connection superuser) throws SQLException {
        assertThat(select(superuser, SUSPENSE_THAT_DISAGREES))
                .as("unmatched captures that differ between payments and ledger")
                .isEmpty();
        assertThat(select(superuser, SUSPENSE_NOBODY_IS_ASKED_ABOUT))
                .as("money in suspense without an open event about it")
                .isEmpty();
        assertThat(select(superuser, RELEASED_WITHOUT_A_REASON))
                .as("money that left suspense without a captured payment or a closed event")
                .isEmpty();
    }

    private static List<String> texts(long[] amounts) {
        return Arrays.stream(amounts).sorted().mapToObj(Long::toString).toList();
    }

    private static BigInteger sum(long[] amounts) {
        return Arrays.stream(amounts).mapToObj(BigInteger::valueOf).reduce(BigInteger.ZERO, BigInteger::add);
    }

    private static List<String> select(Connection connection, String sql) throws SQLException {
        try (var rows = connection.createStatement().executeQuery(sql)) {
            var values = new ArrayList<String>();
            while (rows.next()) {
                values.add(rows.getString(1));
            }
            return values;
        }
    }
}
