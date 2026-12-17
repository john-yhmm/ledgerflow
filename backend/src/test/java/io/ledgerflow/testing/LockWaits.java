package io.ledgerflow.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.time.Duration;

/** Proof that two sessions really met. A race test that only starts threads may never produce the race. */
public final class LockWaits {

    private static final String BLOCKED = """
            SELECT count(*) FROM pg_stat_activity
            WHERE usename = 'ledgerflow_app' AND wait_event_type = 'Lock' AND cardinality(pg_blocking_pids(pid)) > 0
            """;

    private LockWaits() {}

    public static void awaitOneBlockedSession() {
        awaitBlockedSessions(1);
    }

    /** Waits until PostgreSQL reports this many application sessions as blocked by others. Fails if it never happens. */
    public static void awaitBlockedSessions(int expected) {
        // Below the 3 s lock_timeout of the role, so that a timeout is not mistaken for a wait.
        await("sessions blocked by others")
                .pollInterval(Duration.ofMillis(20))
                .atMost(Duration.ofMillis(2_500))
                .untilAsserted(() -> assertThat(blockedSessions()).isEqualTo(expected));
    }

    /** Waits until a statement that starts like this is blocked, and returns the process id of its session. */
    public static int awaitBlockedStatement(String start, Duration atMost) {
        return await("a blocked statement: " + start)
                .pollInterval(Duration.ofMillis(20))
                .atMost(atMost)
                .until(() -> blockedBackend(start), pid -> pid != 0);
    }

    /** After its client has died, PostgreSQL needs a moment to notice it and to roll the transaction back. */
    public static void awaitEndOfSession(int pid) {
        await("the end of session " + pid)
                .atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(count("SELECT count(*) FROM pg_stat_activity WHERE pid = " + pid))
                        .isZero());
    }

    private static int blockedBackend(String start) throws SQLException {
        return count("""
                SELECT coalesce(max(pid), 0) FROM pg_stat_activity
                WHERE usename = 'ledgerflow_app' AND wait_event_type = 'Lock' AND query LIKE '%s%%'""".formatted(start));
    }

    private static int blockedSessions() throws SQLException {
        return count(BLOCKED);
    }

    private static int count(String sql) throws SQLException {
        try (var superuser = TestDatabase.connect(Role.SUPERUSER);
                var rows = superuser.createStatement().executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
