package io.ledgerflow.payments;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static io.ledgerflow.testing.SimpayWebhook.captured;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;

/** Money that the provider reports and that we cannot match is in the books, once, until it is matched. */
class SuspenseIT extends DatabaseTest {

    @Autowired
    InboxWorker worker;

    @Autowired
    Inbox inbox;

    @Autowired
    Suspense suspense;

    @Autowired
    JdbcClient database;

    @Test
    void a_wrong_amount_is_booked_to_suspense_together_with_its_quarantine() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 90_000));

        worker.processNext();

        assertThat(status("msg_1")).isEqualTo("QUARANTINED AMOUNT_MISMATCH");
        assertThat(database.sql("""
                                SELECT e.accounting_date || ' ' || (e.effective_at AT TIME ZONE 'UTC') || ' '
                                       || string_agg(l.side || l.account_code || ' ' || l.amount_minor, ', '
                                                     ORDER BY l.side DESC)
                                FROM ledger.journal_entry e JOIN ledger.journal_line l ON l.entry_id = e.id
                                GROUP BY e.id""").query(String.class).single())
                .isEqualTo("2026-12-01 2026-12-01 03:00:00 D1100 90000, C2900 90000");
        // PostgreSQL records in each row which transaction wrote it.
        assertThat(database.sql("""
                                SELECT xmin::text FROM payments.provider_event
                                UNION SELECT xmin::text FROM payments.unmatched_capture
                                UNION SELECT xmin::text FROM ledger.journal_entry""").query(String.class).list()).hasSize(1);
        assertThat(database.sql("""
                                SELECT correlation_id FROM payments.provider_event
                                UNION SELECT correlation_id FROM ledger.journal_entry""").query(UUID.class).list()).hasSize(1);
        expectSuspense(90_000);
    }

    @Test
    void a_second_capture_is_booked_to_suspense_beside_the_first_one() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000).replace("T03:00", "T03:07"));

        processAll();

        expectCaptures(100_000);
        expectSuspense(100_000);
    }

    @Test
    void a_capture_whose_payment_never_appears_is_booked_to_suspense_after_the_last_attempt() {
        deliver("msg_1", captured("pay_1", 100_000));
        for (var attempt = 1; attempt <= 9; attempt++) {
            worker.processNext();
            makeEventsDue();
        }
        assertThat(entries()).as("still being retried").isZero();

        worker.processNext();

        assertThat(status("msg_1")).isEqualTo("QUARANTINED ATTEMPTS_EXHAUSTED");
        expectSuspense(100_000);
    }

    /** The entry needs some time. When the provider gives none that can be true, it is when we heard about it. */
    @ParameterizedTest
    @CsvSource({
        "'\"timestamp\"', '\"time\"', TIME_INVALID",
        "2026-12-01T03:00:00Z, 2999-12-01T03:00:00Z, TIME_IN_FUTURE",
        "2026-12-01T03:00:00Z, 2025-12-01T03:00:00Z, TIME_BEFORE_BOOKS"
    })
    void without_a_believable_time_the_entry_has_the_time_of_arrival(String good, String bad, String reason) {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000).replace(good, bad));

        worker.processNext();

        assertThat(status("msg_1")).isEqualTo("QUARANTINED " + reason);
        assertThat(database.sql("""
                                SELECT j.effective_at = e.received_at
                                       AND j.accounting_date = (e.received_at AT TIME ZONE 'Asia/Bangkok')::date
                                FROM ledger.journal_entry j, payments.provider_event e""").query(Boolean.class).single()).isTrue();
        expectSuspense(100_000);
    }

    @Test
    void the_same_capture_in_two_webhooks_is_booked_once() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 90_000));
        deliver("msg_2", captured("pay_1", 90_000));

        processAll();

        assertThat(status("msg_2")).isEqualTo("QUARANTINED AMOUNT_MISMATCH");
        expectSuspense(90_000);
    }

    @Test
    void the_same_capture_without_a_time_in_two_webhooks_is_booked_once() {
        deliver("msg_1", captured("pay_1", 90_000).replace("timestamp", "time"));
        deliver("msg_2", captured("pay_1", 90_000).replace("timestamp", "time"));

        processAll();

        expectSuspense(90_000);
    }

    @ParameterizedTest
    @CsvSource({"pay_1, pay_2", "T03:00, T03:05", "90000, 90001"})
    void another_payment_time_or_amount_is_other_money(String one, String other) {
        deliver("msg_1", captured("pay_1", 90_000));
        deliver("msg_2", captured("pay_1", 90_000).replace(one, other));

        useUpAllAttempts();

        expectSuspense(90_000, other.equals("90001") ? 90_001 : 90_000);
    }

    /** Two different payments may be behind them, and nobody can tell. Too much in suspense is better than too little. */
    @Test
    void captures_without_a_readable_payment_are_booked_separately() {
        deliver("msg_1", captured("pay.1", 50_000));
        deliver("msg_2", captured("pay.2", 50_000));

        processAll();

        expectSuspense(50_000, 50_000);
    }

    @Test
    void the_same_capture_in_two_webhooks_at_the_same_moment_is_booked_once() throws Exception {
        deliver("msg_1", captured("pay_1", 90_000).replace("timestamp", "time"));
        deliver("msg_2", captured("pay_1", 90_000).replace("timestamp", "time"));

        CompletableFuture<Boolean> first;
        CompletableFuture<Boolean> second;
        try (var blocker = TestDatabase.connect(Role.SUPERUSER)) {
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("LOCK TABLE payments.unmatched_capture IN SHARE MODE");
            first = CompletableFuture.supplyAsync(worker::processNext);
            second = CompletableFuture.supplyAsync(worker::processNext);
            LockWaits.awaitBlockedSessions(2);
            blocker.rollback();
        }

        assertThat(first.join()).isTrue();
        assertThat(second.join()).isTrue();
        assertThat(status("msg_1")).isEqualTo("QUARANTINED TIME_INVALID");
        assertThat(status("msg_2")).isEqualTo("QUARANTINED TIME_INVALID");
        expectSuspense(90_000);
    }

    @ParameterizedTest
    @CsvSource({
        "THB, USD, AMOUNT_MISMATCH",
        "90000, 900.00, AMOUNT_INVALID",
        "THB, baht, CURRENCY_INVALID",
        "captured, refunded, TYPE_NOT_SUPPORTED"
    })
    void what_cannot_be_booked_in_baht_or_is_no_capture_stays_out_of_the_books(String good, String bad, String reason) {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 90_000).replace(good, bad));

        worker.processNext();

        assertThat(status("msg_1")).isEqualTo("QUARANTINED " + reason);
    }

    @Test
    void money_that_is_already_captured_is_not_booked_again() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000).replace("timestamp", "time"));

        processAll();

        assertThat(status("msg_2")).isEqualTo("QUARANTINED TIME_INVALID");
        expectCaptures(100_000);
    }

    @Test
    void after_a_late_registration_the_money_moves_from_suspense_to_the_payment() {
        deliver("msg_1", captured("pay_1", 100_000));
        useUpAllAttempts();
        registerPayment("pay_1", 100_000);

        requeue("msg_1");
        assertThat(database.sql("SELECT count(*) FROM payments.unmatched_capture WHERE released_at IS NULL")
                        .query(Long.class)
                        .single())
                .as("stays in the books while it is tried again")
                .isEqualTo(1);
        worker.processNext();

        assertThat(status("msg_1")).isEqualTo("PROCESSED");
        // Both on the day of the release. 1100 would otherwise count twice for the days in between.
        assertThat(database.sql("""
                                SELECT posting_type || ' ' || revision || ' '
                                       || (accounting_date = (posted_at AT TIME ZONE 'Asia/Bangkok')::date) || ' '
                                       || (effective_at AT TIME ZONE 'UTC')::date
                                FROM ledger.journal_entry WHERE posting_type = 'PAYMENT_CAPTURE'""").query(String.class).single()).isEqualTo("PAYMENT_CAPTURE 1 true 2026-12-01");
        expectCaptures(100_000);
        expectReleases(1);
    }

    @Test
    void a_second_webhook_for_the_capture_releases_the_money_as_well() {
        deliver("msg_1", captured("pay_1", 100_000));
        useUpAllAttempts();
        registerPayment("pay_1", 100_000);

        deliver("msg_2", captured("pay_1", 100_000));
        worker.processNext();

        expectCaptures(100_000);
        expectReleases(1);
    }

    @Test
    void a_report_without_a_time_is_released_by_the_complete_one() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000).replace("timestamp", "time"));
        worker.processNext();

        deliver("msg_2", captured("pay_1", 100_000));
        worker.processNext();

        expectCaptures(100_000);
        expectReleases(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pay_1 T03:05 100000", "pay_2 T03:00 100000", "pay_1 T03:00 99999"})
    void money_that_differs_in_payment_time_or_amount_stays_in_suspense(String other) {
        var parts = other.split(" ");
        var amount = Long.parseLong(parts[2]);
        deliver("msg_1", captured(parts[0], amount).replace("T03:00", parts[1]));
        useUpAllAttempts();
        registerPayment("pay_1", 100_000);

        deliver("msg_2", captured("pay_1", 100_000));
        worker.processNext();

        expectCaptures(100_000);
        expectSuspense(amount);
    }

    /** Payment ids are only unique within one provider. */
    @Test
    void the_same_payment_id_at_another_provider_is_other_money_and_stays_in_suspense() {
        deliver("msg_1", captured("pay_1", 100_000));
        deliver(
                "otherpay",
                SimpayWebhook.signed(
                        "msg_2",
                        Instant.now().getEpochSecond(),
                        captured("pay_1", 100_000).getBytes(UTF_8),
                        SimpayWebhook.OTHERPAY_SECRET));
        useUpAllAttempts();
        assertThat(entries()).isEqualTo(2);
        asSuperuser("""
                INSERT INTO payments.payment (id, provider, provider_payment_id, order_reference, amount_minor, currency,
                                              status, version)
                VALUES (gen_random_uuid(), 'otherpay', 'pay_1', 'order-1', 100000, 'THB', 'PENDING', 0)""");

        requeue("msg_2");
        worker.processNext();

        assertThat(status("msg_2")).isEqualTo("PROCESSED");
        assertThat(database.sql("SELECT provider FROM payments.unmatched_capture WHERE released_at IS NULL")
                        .query(String.class)
                        .single())
                .isEqualTo("simpay");
        expectCaptures(100_000);
        expectSuspense(100_000);
        expectReleases(1);
    }

    @Test
    void another_amount_without_a_time_is_booked_although_the_payment_is_captured() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 90_000).replace("timestamp", "time"));

        processAll();

        expectCaptures(100_000);
        expectSuspense(90_000);
    }

    @Test
    void a_worker_whose_claim_was_taken_over_books_nothing() {
        deliver("msg_1", captured("pay_1", 100_000));
        var old = inbox.claimNext().orElseThrow();
        makeEventsDue();
        var current = inbox.claimNext().orElseThrow();
        var facts = EventReader.read(old.body(), old.receivedAt()).facts();

        suspense.quarantine(old, facts, Reason.ATTEMPTS_EXHAUSTED, null);
        assertThat(entries()).isZero();

        suspense.quarantine(current, facts, Reason.ATTEMPTS_EXHAUSTED, null);
        expectSuspense(100_000);
    }

    /** The second event ended because of a bug, so its money was not booked. The first one must not cover that up. */
    @Test
    void an_unreadable_payment_in_suspense_does_not_hide_another_one_that_is_not() {
        deliver("msg_1", captured("pay.1", 50_000));
        worker.processNext();
        asSuperuser("""
                INSERT INTO payments.provider_event
                    (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id, status, reason_code,
                     finished_at, event_type, reported_amount_minor, reported_currency, occurred_at)
                SELECT gen_random_uuid(), provider, 'msg_2', '', sent_at, signature, key_id, gen_random_uuid(), status,
                       'DATABASE_REJECTED', finished_at, event_type, reported_amount_minor, reported_currency, occurred_at
                FROM payments.provider_event""");

        list().expectBody().json("""
                        {"capturesInSuspense": [{"currency": "THB", "amountMinor": 50000}],
                         "capturesNotInLedger": [{"currency": "THB", "amountMinor": 50000}],
                         "events": [{"webhookId": "msg_1", "inSuspense": true},
                                    {"webhookId": "msg_2", "inSuspense": false}]}""");
        expectSuspense(50_000);
    }

    @ParameterizedTest
    @CsvSource(
            quoteCharacter = '"',
            value = {
                "NULL, NULL, 1, unmatched_capture_payment_or_event",
                "'pay_1', (SELECT id FROM payments.provider_event), 1, unmatched_capture_payment_or_event",
                "'pay_1', NULL, 0, unmatched_capture_amount_positive"
            })
    void the_database_refuses_rows_that_mean_nothing(String payment, String event, int amount, String constraint) {
        deliver("msg_1", captured("pay_1", 100_000));
        var row = "INSERT INTO payments.unmatched_capture (id, provider, provider_payment_id, unreadable_in_event,"
                + " time_is_usable, amount_minor, currency) VALUES (gen_random_uuid(), 'simpay', %s, %s, false, %d, 'THB')";

        assertThat(Rejection.of(() ->
                        database.sql(row.formatted(payment, event, amount)).update()))
                .isEqualTo(new Rejection(CHECK_VIOLATION, constraint));
    }

    @Test
    void a_requeue_that_fails_again_books_nothing_more() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 90_000));
        worker.processNext();

        requeue("msg_1");
        worker.processNext();

        assertThat(status("msg_1")).isEqualTo("QUARANTINED AMOUNT_MISMATCH");
        expectSuspense(90_000);
    }

    @Test
    void if_the_commit_fails_nothing_is_saved_and_the_event_is_tried_again() throws SQLException {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 90_000));
        failEveryInsertAtCommit();
        try {
            worker.processNext();

            assertThat(status("msg_1")).isEqualTo("RECEIVED");
            assertThat(entries()).isZero();
        } finally {
            asOwner("DROP FUNCTION payments.fail_at_commit() CASCADE");
        }

        makeEventsDue();
        worker.processNext();

        assertThat(status("msg_1")).isEqualTo("QUARANTINED AMOUNT_MISMATCH");
        expectSuspense(90_000);
    }

    /** The event must come to an end even if its money can never be booked. */
    @Test
    void if_booking_fails_every_time_the_event_is_quarantined_without_an_entry() throws SQLException {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 90_000));
        failEveryInsertAtCommit();
        try {
            for (var attempt = 1; attempt <= 10; attempt++) {
                worker.processNext();
                makeEventsDue();
            }
        } finally {
            asOwner("DROP FUNCTION payments.fail_at_commit() CASCADE");
        }

        assertThat(status("msg_1")).isEqualTo("QUARANTINED ATTEMPTS_EXHAUSTED");
        list().expectBody().json("""
                        {"count": 1, "capturesInSuspense": [],
                         "capturesNotInLedger": [{"currency": "THB", "amountMinor": 90000}],
                         "events": [{"inSuspense": false}]}""");
    }

    @Test
    void the_list_shows_what_is_in_suspense_and_what_is_not() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 90_000));
        deliver("msg_2", captured("pay_1", 90_000));
        deliver("msg_3", captured("pay.x", 5_000));
        deliver("msg_4", captured("pay_1", 100_000).replace("THB", "USD"));
        processAll();

        list().expectStatus()
                .isOk()
                .expectBody()
                .json("""
                        {"count": 4,
                         "capturesInSuspense": [{"currency": "THB", "amountMinor": 95000}],
                         "capturesNotInLedger": [{"currency": "USD", "amountMinor": 100000}],
                         "unclear": 0}""")
                .jsonPath("$.events[*].inSuspense")
                .isEqualTo(List.of(true, true, true, false));
        expectSuspense(90_000, 5_000);
    }

    private void processAll() {
        while (worker.processNext()) {}
    }

    private void useUpAllAttempts() {
        for (var attempt = 1; attempt <= 10; attempt++) {
            processAll();
            makeEventsDue();
        }
    }

    private void makeEventsDue() {
        database.sql("UPDATE payments.provider_event SET next_attempt_at = now()")
                .update();
    }

    private String status(String webhookId) {
        return database.sql(
                        "SELECT concat_ws(' ', status, reason_code) FROM payments.provider_event WHERE webhook_id = ?")
                .param(webhookId)
                .query(String.class)
                .single();
    }

    private long entries() {
        return database.sql("SELECT count(*) FROM ledger.journal_entry")
                .query(Long.class)
                .single();
    }

    private void requeue(String webhookId) {
        var id = database.sql("SELECT id FROM payments.provider_event WHERE webhook_id = ?")
                .param(webhookId)
                .query(UUID.class)
                .single();
        http.post()
                .uri("/api/v1/provider-events/{id}/requeue", id)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(APPLICATION_JSON)
                .body("{\"reason\": \"try again\"}")
                .exchange()
                .expectStatus()
                .isNoContent();
    }

    private ResponseSpec list() {
        return http.get()
                .uri("/api/v1/provider-events?status=QUARANTINED")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange();
    }

    private static void failEveryInsertAtCommit() throws SQLException {
        asOwner("""
                CREATE FUNCTION payments.fail_at_commit() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'simulated' USING ERRCODE = '40001'; END $$""");
        asOwner("""
                CREATE CONSTRAINT TRIGGER fail_at_commit AFTER INSERT ON payments.unmatched_capture
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION payments.fail_at_commit()""");
    }

    private static void asOwner(String statement) throws SQLException {
        try (var owner = TestDatabase.connect(Role.OWNER);
                var command = owner.createStatement()) {
            command.execute(statement);
        }
    }
}
