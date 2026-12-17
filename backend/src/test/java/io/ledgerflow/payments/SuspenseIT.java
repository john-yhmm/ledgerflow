package io.ledgerflow.payments;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static io.ledgerflow.testing.Rejection.RESTRICT_VIOLATION;
import static io.ledgerflow.testing.SimpayWebhook.captured;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import io.ledgerflow.payments.EventReader.Understood;
import io.ledgerflow.payments.Inbox.Claim;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.time.Duration;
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
import org.springframework.transaction.support.TransactionTemplate;

/** Money that the provider reports and that we cannot match is in the books, once, until it is matched. */
class SuspenseIT extends DatabaseTest {

    @Autowired
    InboxWorker worker;

    @Autowired
    Inbox inbox;

    @Autowired
    Suspense suspense;

    @Autowired
    EventProcessor processor;

    @Autowired
    Payments payments;

    @Autowired
    TransactionTemplate transaction;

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
        assertThat(openCaptures())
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

    /**
     * The contract says that the same event always has the same time. Two impossible times are therefore two captures,
     * and neither of them is the one with a good time.
     */
    @Test
    void captures_with_impossible_times_are_not_released_by_another_capture() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000).replace("2026", "2999"));
        deliver("msg_2", captured("pay_1", 100_000).replace("2026", "2998"));
        processAll();

        deliver("msg_3", captured("pay_1", 100_000));
        worker.processNext();

        assertThat(status("msg_3")).isEqualTo("PROCESSED");
        expectCaptures(100_000);
        expectSuspense(100_000, 100_000);
    }

    @Test
    void an_impossible_time_is_other_money_than_the_capture_we_know() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000).replace("2026", "2999"));

        processAll();

        assertThat(status("msg_2")).isEqualTo("QUARANTINED TIME_IN_FUTURE");
        expectCaptures(100_000);
        expectSuspense(100_000);
    }

    /** The clock of the provider was ahead. Reported again later, the same time is possible. */
    @Test
    void a_time_that_was_impossible_at_first_is_still_the_same_capture_later() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000).replace("T03:00", "T03:20"));
        asSuperuser("UPDATE payments.provider_event SET received_at = '2026-12-01T03:00:00Z'");
        worker.processNext();
        assertThat(status("msg_1")).isEqualTo("QUARANTINED TIME_IN_FUTURE");
        deliver("msg_2", captured("pay_1", 100_000));
        worker.processNext();

        deliver("msg_3", captured("pay_1", 100_000).replace("T03:00", "T03:20"));
        worker.processNext();

        assertThat(status("msg_3")).isEqualTo("QUARANTINED SECOND_CAPTURE");
        expectCaptures(100_000);
        expectSuspense(100_000);
    }

    /** Until the payment is captured, nobody can tell that both reports mean the same money. */
    @Test
    void reports_with_and_without_a_time_are_both_released_by_their_capture() {
        deliver("msg_1", captured("pay_1", 100_000).replace("timestamp", "time"));
        deliver("msg_2", captured("pay_1", 100_000));
        useUpAllAttempts();
        assertThat(openCaptures()).isEqualTo(2);
        registerPayment("pay_1", 100_000);

        requeue("msg_2");
        worker.processNext();

        expectCaptures(100_000);
        expectReleases(2);
    }

    /** Whoever looks for the capture before waiting would not see one that was made in the meantime. */
    @Test
    void whether_the_money_is_captured_is_decided_after_waiting() {
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000));
        var capturing = inbox.claimNext().orElseThrow();
        var givenUp = inbox.claimNext().orElseThrow();

        var second = transaction.execute(status -> {
            suspense.lock("simpay", factsOf(capturing));
            var givingUp = CompletableFuture.runAsync(
                    () -> suspense.quarantine(givenUp, factsOf(givenUp), Reason.ATTEMPTS_EXHAUSTED, null));
            LockWaits.awaitOneBlockedSession();
            registerPayment("pay_1", 100_000);
            processor.process(capturing, (Understood) EventReader.read(capturing.body(), capturing.receivedAt()));
            return givingUp;
        });

        second.join();
        expectCaptures(100_000);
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

    /**
     * The first worker books the money, because the payment is not registered. It is registered before that is
     * committed, and the second worker captures it from another webhook. Neither sees what the other is doing, and there
     * was no payment that the first one could have locked.
     */
    @Test
    void money_booked_while_its_payment_is_being_registered_is_not_counted_twice() throws Exception {
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000));
        var claim = inbox.claimNext().orElseThrow();

        var second = transaction.execute(status -> {
            suspense.quarantine(claim, factsOf(claim), Reason.ATTEMPTS_EXHAUSTED, "PAYMENT_NOT_REGISTERED");
            registerPayment("pay_1", 100_000);
            var capturing = CompletableFuture.supplyAsync(worker::processNext);
            LockWaits.awaitOneBlockedSession();
            return capturing;
        });

        assertThat(second.join()).isTrue();
        assertThat(status("msg_2")).isEqualTo("PROCESSED");
        expectCaptures(100_000);
        expectReleases(1);
    }

    /** The other way round: the capture is not committed yet when another webhook for it is given up. */
    @Test
    void money_is_not_booked_to_suspense_while_it_is_being_captured() throws Exception {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000));
        var capturing = inbox.claimNext().orElseThrow();
        var givenUp = inbox.claimNext().orElseThrow();

        var second = transaction.execute(status -> {
            processor.process(capturing, (Understood) EventReader.read(capturing.body(), capturing.receivedAt()));
            var givingUp = CompletableFuture.runAsync(
                    () -> suspense.quarantine(givenUp, factsOf(givenUp), Reason.ATTEMPTS_EXHAUSTED, null));
            LockWaits.awaitOneBlockedSession();
            return givingUp;
        });

        second.join();
        assertThat(database.sql("SELECT count(*) FROM payments.provider_event WHERE status = 'QUARANTINED'")
                        .query(Long.class)
                        .single())
                .isEqualTo(1);
        expectCaptures(100_000);
    }

    /** In another order, each would wait for what the other one holds, and PostgreSQL would have to abort one of them. */
    @Test
    void a_worker_that_waits_for_the_reports_does_not_hold_the_payment_yet() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));

        var second = transaction.execute(status -> {
            suspense.lock("simpay", new EventFacts(null, "pay_1", null, null, null));
            var capturing = CompletableFuture.supplyAsync(worker::processNext);
            LockWaits.awaitOneBlockedSession();
            assertThat(payments.findByProviderAndProviderPaymentId("simpay", "pay_1"))
                    .isPresent();
            return capturing;
        });

        assertThat(second.join()).isTrue();
        assertThat(database.sql("SELECT status || ' ' || attempts FROM payments.provider_event")
                        .query(String.class)
                        .single())
                .isEqualTo("PROCESSED 1");
        expectCaptures(100_000);
    }

    /** The lock is for one payment, not for all of them. */
    @Test
    void booking_one_payment_does_not_hold_up_another() {
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_2", 50_000));
        registerPayment("pay_2", 50_000);
        var claim = inbox.claimNext().orElseThrow();

        transaction.executeWithoutResult(status -> {
            suspense.quarantine(claim, factsOf(claim), Reason.ATTEMPTS_EXHAUSTED, "PAYMENT_NOT_REGISTERED");
            assertThat(CompletableFuture.supplyAsync(worker::processNext))
                    .succeedsWithin(Duration.ofSeconds(2))
                    .isEqualTo(true);
        });

        expectCaptures(50_000);
        expectSuspense(100_000);
    }

    @Test
    void if_the_commit_of_a_release_fails_the_money_stays_in_suspense_and_a_retry_works() throws SQLException {
        deliver("msg_1", captured("pay_1", 100_000));
        useUpAllAttempts();
        registerPayment("pay_1", 100_000);
        requeue("msg_1");
        failAtCommit("UPDATE ON payments.unmatched_capture");
        try {
            worker.processNext();

            assertThat(status("msg_1")).isEqualTo("RECEIVED");
            assertThat(entries()).isEqualTo(1);
            assertThat(openCaptures()).isEqualTo(1);
        } finally {
            asOwner("DROP FUNCTION payments.fail_at_commit() CASCADE");
        }

        makeEventsDue();
        worker.processNext();

        assertThat(status("msg_1")).isEqualTo("PROCESSED");
        expectCaptures(100_000);
        expectReleases(1);
    }

    /** The correction compares the entry with the posting rules, so a capture from suspense must look like any other. */
    @Test
    void a_capture_that_came_from_suspense_is_corrected_like_any_other() {
        deliver("msg_1", captured("pay_1", 100_000));
        useUpAllAttempts();
        var payment = registerPayment("pay_1", 100_000);
        requeue("msg_1");
        worker.processNext();

        correct(payment).expectStatus().isEqualTo(409);
        asSuperuser("""
                SET session_replication_role = replica;
                UPDATE ledger.journal_line SET side = CASE side WHEN 'D' THEN 'C' ELSE 'D' END
                WHERE entry_id = (SELECT id FROM ledger.journal_entry WHERE posting_type = 'PAYMENT_CAPTURE')""");
        correct(payment).expectStatus().isNoContent();

        expectCaptures(100_000);
        expectReleases(1);
        expectCorrections(1);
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
        var facts = factsOf(old);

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

    /** The same payment and amount at another time, and only the first one is booked. */
    @Test
    void a_capture_in_suspense_does_not_hide_one_at_another_time_that_is_not() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 90_000));
        worker.processNext();
        asSuperuser("""
                INSERT INTO payments.provider_event
                    (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id, status, reason_code,
                     finished_at, event_type, provider_payment_id, reported_amount_minor, reported_currency, occurred_at)
                SELECT gen_random_uuid(), provider, 'msg_2', '', sent_at, signature, key_id, gen_random_uuid(), status,
                       'DATABASE_REJECTED', finished_at, event_type, provider_payment_id, reported_amount_minor,
                       reported_currency, occurred_at + interval '5 minutes'
                FROM payments.provider_event""");

        list().expectBody().json("""
                        {"capturesInSuspense": [{"currency": "THB", "amountMinor": 90000}],
                         "capturesNotInLedger": [{"currency": "THB", "amountMinor": 90000}],
                         "events": [{"webhookId": "msg_1", "inSuspense": true},
                                    {"webhookId": "msg_2", "inSuspense": false}]}""");
        expectSuspense(90_000);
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
                + " amount_minor, currency) VALUES (gen_random_uuid(), 'simpay', %s, %s, %d, 'THB')";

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
        failAtCommit("INSERT ON payments.unmatched_capture");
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
        failAtCommit("INSERT ON payments.unmatched_capture");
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

        // Once the cause is gone, a requeue books the money.
        requeue("msg_1");
        worker.processNext();
        expectSuspense(90_000);
    }

    /** The payment is captured with the same amount, but at another time. That does not make this money disappear. */
    @Test
    void a_second_charge_that_could_not_be_booked_is_still_shown() throws SQLException {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        worker.processNext();
        deliver("msg_2", captured("pay_1", 100_000).replace("T03:00", "T03:07"));
        failAtCommit("INSERT ON payments.unmatched_capture");
        try {
            for (var attempt = 1; attempt <= 10; attempt++) {
                worker.processNext();
                makeEventsDue();
            }
        } finally {
            asOwner("DROP FUNCTION payments.fail_at_commit() CASCADE");
        }

        assertThat(status("msg_2")).isEqualTo("QUARANTINED ATTEMPTS_EXHAUSTED");
        list().expectBody().json("""
                        {"capturesInSuspense": [],
                         "capturesNotInLedger": [{"currency": "THB", "amountMinor": 100000}]}""");
        expectCaptures(100_000);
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

    @ParameterizedTest
    @ValueSource(strings = {"NULL", "now() + interval '1 day'"})
    void a_release_is_decided_once(String change) {
        deliver("msg_1", captured("pay_1", 100_000));
        useUpAllAttempts();
        registerPayment("pay_1", 100_000);
        requeue("msg_1");
        worker.processNext();

        assertThat(Rejection.of(() -> database.sql("UPDATE payments.unmatched_capture SET released_at = " + change)
                        .update()))
                .isEqualTo(new Rejection(RESTRICT_VIOLATION, "unmatched_capture_released_once"));

        expectCaptures(100_000);
        expectReleases(1);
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

    private long openCaptures() {
        return database.sql("SELECT count(*) FROM payments.unmatched_capture WHERE released_at IS NULL")
                .query(Long.class)
                .single();
    }

    private static EventFacts factsOf(Claim claim) {
        return EventReader.read(claim.body(), claim.receivedAt()).facts();
    }

    private ResponseSpec correct(UUID payment) {
        return http.post()
                .uri("/api/v1/payments/{id}/capture-entry/correct", payment)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(APPLICATION_JSON)
                .body("{\"reason\": \"accounts were swapped\"}")
                .exchange();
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

    private static void failAtCommit(String change) throws SQLException {
        asOwner("""
                CREATE FUNCTION payments.fail_at_commit() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'simulated' USING ERRCODE = '40001'; END $$""");
        asOwner("""
                CREATE CONSTRAINT TRIGGER fail_at_commit AFTER %s
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION payments.fail_at_commit()""".formatted(change));
    }

    private static void asOwner(String statement) throws SQLException {
        try (var owner = TestDatabase.connect(Role.OWNER);
                var command = owner.createStatement()) {
            command.execute(statement);
        }
    }
}
