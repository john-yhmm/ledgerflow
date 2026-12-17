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

    private static final String CAPTURES_WITH_WRONG_LINES = """
            SELECT e.id::text
            FROM ledger.journal_entry e LEFT JOIN ledger.journal_line l ON l.entry_id = e.id
            WHERE e.posting_type = 'PAYMENT_CAPTURE'
            GROUP BY e.id, e.source_id
            HAVING array_agg(l.account_code || l.side ORDER BY l.account_code) <> ARRAY['1100D', '2100C']
                OR bool_or(l.payment_id IS DISTINCT FROM e.source_id)
            """;

    private static final String CAPTURED_AMOUNTS = """
            SELECT e.total_minor::text FROM ledger.journal_entry e
            WHERE e.posting_type = 'PAYMENT_CAPTURE' ORDER BY e.total_minor
            """;

    private static final String BALANCES = """
            SELECT a.code || '=' || coalesce(sum(CASE l.side WHEN 'D' THEN l.amount_minor ELSE -l.amount_minor END), 0)
            FROM ledger.ledger_account a LEFT JOIN ledger.journal_line l ON l.account_code = a.code
            GROUP BY a.code ORDER BY a.code
            """;

    /** Payment, journal entry and outbox event must tell the same story, or one of them was saved alone. */
    private static final String PAYMENTS_THAT_DISAGREE = """
            SELECT coalesce(p.id, e.source_id, o.subject_id)::text
            FROM (SELECT * FROM payments.payment WHERE status = 'CAPTURED') p
            FULL JOIN (SELECT * FROM ledger.journal_entry WHERE posting_type = 'PAYMENT_CAPTURE') e
                ON e.source_id = p.id
            FULL JOIN messaging.outbox_event o ON o.subject_id = coalesce(p.id, e.source_id)
            WHERE p.id IS NULL OR e.id IS NULL OR o.id IS NULL
                OR e.total_minor <> p.amount_minor OR e.currency <> p.currency
                OR e.effective_at IS DISTINCT FROM p.captured_at
                OR e.accounting_date <> (p.captured_at AT TIME ZONE 'Asia/Bangkok')::date
                OR (o.payload::jsonb #>> '{data,amountMinor}')::bigint IS DISTINCT FROM p.amount_minor
                OR (o.payload::jsonb #>> '{data,paymentVersion}')::bigint IS DISTINCT FROM p.version
                OR (o.payload::jsonb ->> 'timestamp')::timestamptz IS DISTINCT FROM p.captured_at
            UNION ALL
            SELECT subject_id::text FROM messaging.outbox_event GROUP BY type, subject_id HAVING count(*) > 1
            """;

    private LedgerOracle() {}

    public static void checkPayments(Connection superuser) throws SQLException {
        assertThat(select(superuser, PAYMENTS_THAT_DISAGREE))
                .as("payments that are not CAPTURED with exactly one matching entry and outbox event")
                .isEmpty();
    }

    public static void check(Connection superuser, long... expectedCaptures) throws SQLException {
        assertThat(select(superuser, UNBALANCED_ENTRIES))
                .as("unbalanced journal entries")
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
