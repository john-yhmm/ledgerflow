package io.ledgerflow.payments;

import static io.ledgerflow.testing.SimpayWebhook.authorized;
import static io.ledgerflow.testing.SimpayWebhook.captured;
import static io.ledgerflow.testing.SimpayWebhook.failed;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.ledger.Ledger;
import io.ledgerflow.ledger.PaymentCapture;
import io.ledgerflow.payments.EventProcessor.Result;
import io.ledgerflow.payments.EventReader.Understood;
import io.ledgerflow.payments.Inbox.Claim;
import io.ledgerflow.shared.Money;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

class EventProcessingIT extends DatabaseTest {

    @Autowired
    InboxWorker worker;

    @Autowired
    Inbox inbox;

    @Autowired
    EventProcessor processor;

    @Autowired
    Ledger ledger;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    JdbcClient database;

    @Test
    void a_capture_changes_payment_ledger_and_outbox_in_one_transaction() {
        var payment = registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));

        assertThat(worker.processNext()).isTrue();

        expectCaptures(100_000);
        assertThat(event("msg_1")).containsEntry("status", "PROCESSED").containsEntry("attempts", 1);
        assertThat(database.sql("SELECT status FROM payments.payment")
                        .query(String.class)
                        .single())
                .isEqualTo("CAPTURED");
        assertThat(database.sql("SELECT payload FROM messaging.outbox_event")
                        .query(String.class)
                        .single())
                .isEqualTo("{\"type\":\"payment.captured\",\"timestamp\":\"2026-12-01T03:00:00Z\",\"data\":{"
                        + "\"paymentId\":\"" + payment + "\",\"orderReference\":\"order-pay_1\","
                        + "\"amountMinor\":100000,\"currency\":\"THB\",\"paymentVersion\":1}}");
        // The day in Bangkok on which the provider captured the money, not the day on which we heard about it.
        assertThat(database.sql("""
                                SELECT accounting_date || ' ' || (effective_at AT TIME ZONE 'UTC')
                                FROM ledger.journal_entry""").query(String.class).single()).isEqualTo("2026-12-01 2026-12-01 03:00:00");
        // PostgreSQL records in each row which transaction wrote it. All four must be the same.
        assertThat(database.sql("""
                                SELECT xmin::text FROM payments.payment
                                UNION SELECT xmin::text FROM ledger.journal_entry
                                UNION SELECT xmin::text FROM messaging.outbox_event
                                UNION SELECT xmin::text FROM payments.provider_event""").query(String.class).list()).hasSize(1);
        assertThat(database.sql("""
                                SELECT correlation_id FROM payments.provider_event
                                UNION SELECT correlation_id FROM ledger.journal_entry
                                UNION SELECT correlation_id FROM messaging.outbox_event""").query(UUID.class).list()).hasSize(1);
    }

    /** Two providers may use the same payment id for different payments. */
    @Test
    void an_event_never_reaches_the_payment_of_another_provider() {
        registerPayment("pay_1", 100_000);
        var body = captured("pay_1", 100_000).getBytes(UTF_8);
        deliver(
                "otherpay",
                SimpayWebhook.signed("msg_1", Instant.now().getEpochSecond(), body, SimpayWebhook.OTHERPAY_SECRET));
        // The same id and content from the other provider is another delivery.
        deliver("msg_1", captured("pay_1", 100_000));
        assertThat(count("payments.provider_event")).isEqualTo(2);

        while (worker.processNext()) {}

        expectCaptures(100_000);
        assertThat(database.sql("SELECT provider || ' ' || status FROM payments.provider_event ORDER BY provider")
                        .query(String.class)
                        .list())
                .containsExactly("otherpay RECEIVED", "simpay PROCESSED");
    }

    @Test
    void a_second_capture_at_another_time_is_quarantined() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000).replace("T03:00:00Z", "T03:07:00Z"));

        while (worker.processNext()) {}

        expectCaptures(100_000);
        assertThat(event("msg_1")).containsEntry("status", "PROCESSED");
        assertThat(event("msg_2"))
                .containsEntry("status", "QUARANTINED")
                .containsEntry("reason_code", "SECOND_CAPTURE");
        expectSuspense(100_000);
    }

    /** Otherwise new events could push an old one back forever. */
    @Test
    void the_event_that_has_been_due_longest_is_taken_first() {
        deliver("msg_1", authorized("pay_1"));
        deliver("msg_2", authorized("pay_2"));
        database.sql(
                        "UPDATE payments.provider_event SET next_attempt_at = now() - interval '1 hour' WHERE webhook_id = 'msg_2'")
                .update();

        assertThat(inbox.claimNext().orElseThrow().id())
                .isEqualTo(event("msg_2").get("id"));
        assertThat(inbox.claimNext().orElseThrow().id())
                .isEqualTo(event("msg_1").get("id"));
    }

    @Test
    void with_nothing_to_do_the_worker_says_so() {
        assertThat(worker.processNext()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "authorized, failed, captured",
        "authorized, captured, failed",
        "failed, authorized, captured",
        "failed, captured, authorized",
        "captured, authorized, failed",
        "captured, failed, authorized"
    })
    void every_order_of_events_gives_the_same_payment_and_ledger(String first, String second, String third) {
        var bodies = Map.of(
                "authorized", authorized("pay_1"), "failed", failed("pay_1"), "captured", captured("pay_1", 100_000));
        registerPayment("pay_1", 100_000);

        for (var type : List.of(first, second, third)) {
            deliver("msg_" + type, bodies.get(type));
            assertThat(worker.processNext()).isTrue();
        }

        expectCaptures(100_000);
        assertThat(count("payments.provider_event WHERE status IN ('PROCESSED', 'IGNORED')"))
                .isEqualTo(3);
    }

    @Test
    void a_failure_reported_after_the_capture_is_ignored_under_its_own_name() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        worker.processNext();
        deliver("msg_2", failed("pay_1"));
        worker.processNext();

        expectCaptures(100_000);
        assertThat(event("msg_2"))
                .containsEntry("status", "IGNORED")
                .containsEntry("reason_code", "FAILED_AFTER_CAPTURE");
    }

    @Test
    void two_ids_for_one_capture_processed_at_the_same_moment_give_one_entry() throws Exception {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000));

        CompletableFuture<Boolean> first;
        CompletableFuture<Boolean> second;
        try (var blocker = lock("SELECT * FROM payments.payment FOR UPDATE")) {
            first = CompletableFuture.supplyAsync(worker::processNext);
            second = CompletableFuture.supplyAsync(worker::processNext);
            // One worker wants to read the payment and already waits for its lock. Without it, the worker would read
            // the
            // old status and wait only when it writes. The other worker waits for the first one.
            LockWaits.awaitBlockedSessions(2);
            LockWaits.awaitBlockedStatement("select", Duration.ofMillis(2_000));
            blocker.rollback();
        }
        assertThat(first.join()).isTrue();
        assertThat(second.join()).isTrue();

        expectCaptures(100_000);
        assertThat(database.sql("SELECT status || ' after ' || attempts FROM payments.provider_event ORDER BY status")
                        .query(String.class)
                        .list())
                .containsExactly("IGNORED after 1", "PROCESSED after 1");
    }

    @Test
    void a_second_worker_passes_over_an_event_that_is_being_processed() throws Exception {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        var claim = inbox.claimNext().orElseThrow();

        CompletableFuture<Result> first;
        try (var blocker = lock("SELECT * FROM payments.payment FOR UPDATE")) {
            first = CompletableFuture.supplyAsync(() -> processor.process(claim, understood(claim)));
            LockWaits.awaitOneBlockedSession();

            // The first worker holds the event. The second must come back at once and not join the queue.
            var second = CompletableFuture.supplyAsync(() -> processor.process(claim, understood(claim)));
            assertThat(second).succeedsWithin(Duration.ofSeconds(1)).isEqualTo(Result.NOT_AVAILABLE);
            blocker.rollback();
        }
        assertThat(first.join()).isEqualTo(Result.DONE);

        // And once it is processed, there is nothing left to do.
        assertThat(processor.process(claim, understood(claim))).isEqualTo(Result.NOT_AVAILABLE);
        expectCaptures(100_000);
    }

    @Test
    void a_worker_whose_claim_was_taken_over_stops_before_changing_anything() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        var old = inbox.claimNext().orElseThrow();
        makeEventsDue();
        var current = inbox.claimNext().orElseThrow();

        assertThat(processor.process(old, understood(old))).isEqualTo(Result.NOT_AVAILABLE);
        assertThat(count("ledger.journal_entry")).isZero();

        assertThat(processor.process(current, understood(current))).isEqualTo(Result.DONE);
        assertThat(event("msg_1")).containsEntry("status", "PROCESSED");
        expectCaptures(100_000);
    }

    @Test
    void two_workers_claim_different_events_without_waiting() throws Exception {
        deliver("msg_1", authorized("pay_1"));
        deliver("msg_2", authorized("pay_2"));

        try (var blocker = lock("SELECT * FROM payments.provider_event WHERE webhook_id = 'msg_1' FOR UPDATE")) {
            var claimed = CompletableFuture.supplyAsync(inbox::claimNext);

            assertThat(claimed)
                    .succeedsWithin(Duration.ofSeconds(1))
                    .satisfies(claim -> assertThat(claim.orElseThrow().id())
                            .isEqualTo(event("msg_2").get("id")));
            blocker.rollback();
        }
    }

    @Test
    void the_attempt_is_counted_and_committed_before_the_work_begins() throws SQLException {
        deliver("msg_1", authorized("pay_1"));

        var claim = inbox.claimNext().orElseThrow();

        assertThat(claim.attempts()).isEqualTo(1);
        // Read by another session, so only committed changes are visible.
        try (var other = TestDatabase.connect(Role.APP);
                var row = other.createStatement()
                        .executeQuery(
                                "SELECT attempts, next_attempt_at - now() > interval '50 seconds'"
                                        + " AND next_attempt_at - now() <= interval '60 seconds' FROM payments.provider_event")) {
            row.next();
            assertThat(row.getInt(1)).isEqualTo(1);
            assertThat(row.getBoolean(2)).as("claimed for 60 seconds").isTrue();
        }
        assertThat(inbox.claimNext()).isEmpty();
    }

    @Test
    void an_event_that_kills_every_worker_is_quarantined_with_its_amount() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        // Ten claims, none of which ever reported back.
        for (var attempt = 1; attempt <= 10; attempt++) {
            assertThat(inbox.claimNext()).isPresent();
            makeEventsDue();
        }

        worker.processNext();

        assertThat(event("msg_1"))
                .containsEntry("status", "QUARANTINED")
                .containsEntry("reason_code", "ATTEMPTS_EXHAUSTED")
                .containsEntry("reported_amount_minor", 100_000L);
        expectSuspense(100_000);
    }

    @Test
    void if_the_commit_fails_nothing_is_saved_and_a_retry_succeeds() throws SQLException {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));

        asOwner("""
                CREATE FUNCTION messaging.fail_at_commit() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'simulated' USING ERRCODE = '40001'; END $$""");
        asOwner("""
                CREATE CONSTRAINT TRIGGER fail_at_commit AFTER INSERT ON messaging.outbox_event
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION messaging.fail_at_commit()""");
        try {
            worker.processNext();

            assertThat(count("ledger.journal_entry")).isZero();
            assertThat(count("messaging.outbox_event")).isZero();
            assertThat(count("payments.payment WHERE status = 'PENDING'")).isEqualTo(1);
            assertThat(event("msg_1"))
                    .containsEntry("status", "RECEIVED")
                    .containsEntry("attempts", 1)
                    .containsEntry("last_error", "40001");
        } finally {
            asOwner("DROP FUNCTION messaging.fail_at_commit() CASCADE");
        }

        makeEventsDue();
        worker.processNext();

        expectCaptures(100_000);
        assertThat(event("msg_1")).containsEntry("status", "PROCESSED").containsEntry("attempts", 2);
    }

    @Test
    void an_event_that_arrives_before_its_payment_is_applied_later() {
        deliver("msg_1", captured("pay_1", 100_000));

        worker.processNext();

        assertThat(event("msg_1"))
                .containsEntry("status", "RECEIVED")
                .containsEntry("last_error", "PAYMENT_NOT_REGISTERED")
                .containsEntry("reported_amount_minor", 100_000L);
        assertThat(database.sql("""
                                SELECT next_attempt_at - now() BETWEEN interval '1 second' AND interval '5 seconds'
                                FROM payments.provider_event""").query(Boolean.class).single())
                .as("tried again after five seconds")
                .isTrue();

        registerPayment("pay_1", 100_000);
        makeEventsDue();
        worker.processNext();

        expectCaptures(100_000);
    }

    @Test
    void a_late_failure_report_cannot_touch_a_newer_claim() {
        deliver("msg_1", authorized("pay_1"));
        var old = inbox.claimNext().orElseThrow();
        makeEventsDue();
        var current = inbox.claimNext().orElseThrow();
        var before = event("msg_1");

        assertThat(inbox.recordFailure(old, EventFacts.NONE, "LATE")).isFalse();

        assertThat(event("msg_1")).isEqualTo(before);
        assertThat(inbox.recordFailure(current, EventFacts.NONE, "CURRENT")).isTrue();
    }

    @Test
    void a_late_failure_report_cannot_reopen_a_finished_event() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        var claim = inbox.claimNext().orElseThrow();
        processor.process(claim, understood(claim));
        var before = event("msg_1");

        assertThat(inbox.recordFailure(claim, EventFacts.NONE, "LATE")).isFalse();

        assertThat(event("msg_1")).isEqualTo(before);
        expectCaptures(100_000);
    }

    /** Must never happen. If it does, a person has to look: it means that the state machine or the lock has a bug. */
    @Test
    void reaching_the_last_protection_against_double_posting_is_not_hidden() throws SQLException {
        var payment = registerPayment("pay_1", 100_000);
        transaction.executeWithoutResult(status -> ledger.postPaymentCapture(
                new PaymentCapture(payment, Money.thb(100_000), Instant.now(), UUID.randomUUID())));
        deliver("msg_1", captured("pay_1", 100_000));

        worker.processNext();

        assertThat(event("msg_1"))
                .containsEntry("status", "QUARANTINED")
                .containsEntry("reason_code", "DATABASE_REJECTED")
                .containsEntry("last_error", "23505")
                .containsEntry("attempts", 1);
        assertThat(count("ledger.journal_entry")).isEqualTo(1);
        assertThat(count("messaging.outbox_event")).isZero();
        // The entry was posted behind the back of the payment, so the final check would rightly complain.
        TestDatabase.emptyTables();
    }

    private static Understood understood(Claim claim) {
        return (Understood) EventReader.read(claim.body(), claim.receivedAt());
    }

    /** As superuser, because the application may not lock rows it cannot update. It only holds the lock. */
    private static Connection lock(String statement) throws SQLException {
        var connection = TestDatabase.connect(Role.SUPERUSER);
        connection.setAutoCommit(false);
        connection.createStatement().execute(statement);
        return connection;
    }

    private static void asOwner(String statement) throws SQLException {
        try (var owner = TestDatabase.connect(Role.OWNER);
                var command = owner.createStatement()) {
            command.execute(statement);
        }
    }

    private void makeEventsDue() {
        database.sql("UPDATE payments.provider_event SET next_attempt_at = now()")
                .update();
    }

    private Map<String, Object> event(String webhookId) {
        return database.sql("""
                        SELECT id, status, reason_code, attempts, attempt_limit, last_error, next_attempt_at,
                               finished_at, event_type, provider_payment_id, reported_amount_minor, reported_currency
                        FROM payments.provider_event WHERE webhook_id = ?""").param(webhookId).query().singleRow();
    }

    private long count(String table) {
        return database.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }
}
