package io.ledgerflow.testing;

import static org.assertj.core.api.Assertions.assertThat;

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
    private static final String CURRENT_CAPTURES = """
            (SELECT * FROM ledger.journal_entry entry
             WHERE entry.posting_type = 'PAYMENT_CAPTURE' AND entry.revision % 2 = 1
               AND NOT EXISTS (SELECT FROM ledger.journal_entry later
                               WHERE later.posting_type = entry.posting_type AND later.source_id = entry.source_id
                                 AND later.revision > entry.revision))""";

    private static final String CAPTURES_WITH_WRONG_LINES = """
            SELECT e.id::text
            FROM %s e LEFT JOIN ledger.journal_line l ON l.entry_id = e.id
            GROUP BY e.id, e.source_id
            HAVING array_agg(l.account_code || l.side ORDER BY l.account_code) <> ARRAY['1100D', '2100C']
                OR bool_or(l.payment_id IS DISTINCT FROM e.source_id)
            """.formatted(CURRENT_CAPTURES);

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

    private static final String CORRECTIONS = "SELECT id::text FROM ledger.journal_entry WHERE revision % 2 = 0";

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
                OR e.total_minor <> p.amount_minor OR e.currency <> p.currency
                OR e.effective_at IS DISTINCT FROM p.captured_at
                OR (e.revision = 1 AND e.accounting_date <> (p.captured_at AT TIME ZONE 'Asia/Bangkok')::date)
                OR (o.payload::jsonb #>> '{data,amountMinor}')::bigint IS DISTINCT FROM p.amount_minor
                OR (o.payload::jsonb #>> '{data,paymentVersion}')::bigint IS DISTINCT FROM p.version
                OR (o.payload::jsonb ->> 'timestamp')::timestamptz IS DISTINCT FROM p.captured_at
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

    public static void check(Connection superuser, long... expectedCaptures) throws SQLException {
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
        assertThat(select(superuser, CAPTURED_AMOUNTS))
                .as("captured amounts in the journal")
                .isEqualTo(Arrays.stream(expectedCaptures)
                        .sorted()
                        .mapToObj(Long::toString)
                        .toList());
        var total = Arrays.stream(expectedCaptures).sum();
        assertThat(select(superuser, BALANCES))
                .as("account balances, debit minus credit")
                .containsExactly("1100=" + total, "2100=" + (total == 0 ? "0" : "-" + total));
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
