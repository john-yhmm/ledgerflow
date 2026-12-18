package io.ledgerflow.payments;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static io.ledgerflow.testing.Rejection.NOT_NULL_VIOLATION;
import static io.ledgerflow.testing.Rejection.RESTRICT_VIOLATION;
import static io.ledgerflow.testing.SimpayWebhook.captured;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;
import org.springframework.transaction.support.TransactionTemplate;

/** An operator decides that a quarantined event will never be processed. */
class EventClosingIT extends DatabaseTest {

    private static final String DOLLARS = captured("pay_1", 100_000).replace("THB", "USD");
    private static final String REFUND = captured("pay_1", 100_000).replace("payment.captured", "refund.created");
    private static final String CLOSE_1000 = "{\"amountMinor\": 100000, \"reason\": \"the provider never had it\"}";
    private static final String CLOSE = "{\"reason\": \"the provider sent nonsense\"}";

    @Autowired
    InboxWorker worker;

    @Autowired
    Inbox inbox;

    @Autowired
    EventClosing closing;

    @Autowired
    CaptureAcceptance acceptance;

    @Autowired
    Suspense suspense;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    JdbcClient database;

    @Test
    void a_closed_event_leaves_the_list_and_all_its_totals_and_stays_stored() {
        quarantine("msg_1", DOLLARS);
        quarantine("msg_2", REFUND);
        quarantine("msg_3", "not json");
        list().expectBody().json("""
                        {"count": 3, "capturesNotInLedger": [{"currency": "USD", "amountMinor": 100000}], "unclear": 2}""");
        var before = evidence();

        close("msg_1", CLOSE_1000).expectStatus().isNoContent();
        close("msg_2", CLOSE_1000).expectStatus().isNoContent();
        close("msg_3", CLOSE).expectStatus().isNoContent();

        list().expectBody().json("""
                        {"count": 0, "capturesInSuspense": [], "capturesNotInLedger": [], "unclear": 0, "events": []}""");
        assertThat(evidence()).isEqualTo(before);
        assertThat(status("msg_1")).isEqualTo("CLOSED ATTEMPTS_EXHAUSTED");
        assertThat(status("msg_2")).isEqualTo("CLOSED TYPE_NOT_SUPPORTED");
        assertThat(status("msg_3")).isEqualTo("CLOSED UNREADABLE");
    }

    /** When it was closed is in the audit log. When it was quarantined would otherwise be lost. */
    @Test
    void a_closed_event_keeps_the_time_of_its_quarantine() {
        quarantine("msg_1", "not json");
        var quarantined = database.sql("SELECT finished_at::text FROM payments.provider_event")
                .query(String.class)
                .single();

        close("msg_1", CLOSE).expectStatus().isNoContent();

        assertThat(database.sql("SELECT finished_at::text FROM payments.provider_event")
                        .query(String.class)
                        .single())
                .isEqualTo(quarantined);
    }

    /** A caller that forgot the lock must not close an event that is being processed or has been. */
    @Test
    void only_a_quarantined_event_is_marked_closed() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));

        assertThatIllegalStateException()
                .isThrownBy(() -> transaction.executeWithoutResult(status -> inbox.markClosed(eventId("msg_1"))));

        worker.processNext();
        assertThat(status("msg_1")).isEqualTo("PROCESSED");
        expectCaptures(100_000);
    }

    @Test
    void closing_is_audited_in_the_same_transaction() {
        quarantine("msg_1", "not json");

        close("msg_1", CLOSE).expectStatus().isNoContent();

        assertThat(asSuperuser("""
                        SELECT a.operator || ' ' || a.reason AS action, a.xmin = e.xmin AS together
                        FROM audit.operator_action a JOIN payments.provider_event e ON e.id = a.subject_id
                        WHERE a.action = 'PROVIDER_EVENT_CLOSED'""")).singleElement().satisfies(row -> {
            assertThat(row.get("action")).isEqualTo("operator the provider sent nonsense");
            assertThat(row.get("together")).isEqualTo(true);
        });
    }

    @Test
    void without_an_audit_row_nothing_is_closed() {
        quarantine("msg_1", "not json");

        var refused = catchThrowableOfType(PSQLException.class, () -> {
            try {
                closing.close(eventId("msg_1"), null, "no operator", null);
            } catch (RuntimeException e) {
                throw (PSQLException) NestedExceptionUtils.getMostSpecificCause(e);
            }
        });
        assertThat(refused.getSQLState()).isEqualTo(NOT_NULL_VIOLATION);
        assertThat(refused.getServerErrorMessage().getTable() + "."
                        + refused.getServerErrorMessage().getColumn())
                .isEqualTo("operator_action.operator");

        assertThat(status("msg_1")).isEqualTo("QUARANTINED UNREADABLE");
    }

    /** The operator has to write down what the list shows, so that nobody closes an event without looking at it. */
    @ParameterizedTest
    @CsvSource({
        "capture, 100001",
        "capture, null",
        "refund, 100001",
        "refund, null",
        "unreadable, 100000",
    })
    void the_amount_must_be_the_reported_one_or_missing_if_none_was_reported(String event, String amount) {
        quarantine(
                "msg_1",
                switch (event) {
                    case "capture" -> DOLLARS;
                    case "refund" -> REFUND;
                    default -> "not json";
                });
        var before = status("msg_1");

        expectRefusal("msg_1", CLOSE_1000.replace("100000", amount), "AMOUNT_NOT_CONFIRMED");

        assertThat(status("msg_1")).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"amountMinor\": 100000}",
                "{\"amountMinor\": 100000, \"reason\": \" \"}",
                "{\"amountMinor\": 100000, \"reason\": \"two\\nlines\"}",
                "{\"amountMinor\": 100000, \"reason\": \"\\u200b\"}",
                "{\"amountMinor\": 100000.5, \"reason\": \"x\"}",
                "{\"amountMinor\": \"100000\", \"reason\": \"x\"}"
            })
    void a_reason_is_required_and_the_amount_must_be_a_whole_number(String body) {
        quarantine("msg_1", DOLLARS);

        close("msg_1", body).expectStatus().isBadRequest();

        assertThat(status("msg_1")).startsWith("QUARANTINED");
    }

    @Test
    void closing_is_refused_without_credentials() {
        quarantine("msg_1", "not json");

        http.post()
                .uri("/api/v1/provider-events/{id}/close", eventId("msg_1"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(CLOSE)
                .exchange()
                .expectStatus()
                .isUnauthorized();

        assertThat(status("msg_1")).isEqualTo("QUARANTINED UNREADABLE");
    }

    @Test
    void closing_accepts_only_json_and_only_by_post() {
        quarantine("msg_1", "not json");

        http.post()
                .uri("/api/v1/provider-events/{id}/close", eventId("msg_1"))
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.TEXT_PLAIN)
                .body(CLOSE)
                .exchange()
                .expectStatus()
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        http.get()
                .uri("/api/v1/provider-events/{id}/close", eventId("msg_1"))
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isForbidden();

        assertThat(status("msg_1")).isEqualTo("QUARANTINED UNREADABLE");
    }

    @Test
    void an_unknown_event_is_not_found() {
        post("close", UUID.randomUUID(), CLOSE)
                .expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("EVENT_NOT_FOUND");
    }

    @Test
    void only_a_quarantined_event_can_be_closed() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        expectRefusal("msg_1", CLOSE_1000, "EVENT_NOT_QUARANTINED");
        worker.processNext();

        expectRefusal("msg_1", CLOSE_1000, "EVENT_NOT_QUARANTINED");
        deliver("msg_2", captured("pay_1", 100_000));
        worker.processNext();
        assertThat(status("msg_2")).isEqualTo("IGNORED NOTHING_NEW");

        expectRefusal("msg_2", CLOSE_1000, "EVENT_NOT_QUARANTINED");

        assertThat(status("msg_1")).isEqualTo("PROCESSED");
        expectCaptures(100_000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"close", "requeue", "accept"})
    void a_closed_event_is_final(String action) {
        quarantine("msg_1", DOLLARS);
        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        post(action, eventId("msg_1"), action.equals("requeue") ? CLOSE : CLOSE_1000)
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("EVENT_NOT_QUARANTINED");

        assertThat(status("msg_1")).startsWith("CLOSED");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "status = 'RECEIVED', reason_code = NULL, finished_at = NULL",
                "status = 'QUARANTINED'",
                "reported_amount_minor = 1",
            })
    void the_database_never_lets_a_closed_event_change(String change) {
        quarantine("msg_1", DOLLARS);
        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        assertThat(Rejection.of(() -> database.sql("UPDATE payments.provider_event SET " + change)
                        .update()))
                .isEqualTo(new Rejection(RESTRICT_VIOLATION, "provider_event_closed_once"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"RECEIVED", "PROCESSED"})
    void the_database_closes_only_a_quarantined_event(String status) {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        if (status.equals("PROCESSED")) {
            worker.processNext();
        }

        assertThat(Rejection.of(() -> database.sql(
                                "UPDATE payments.provider_event SET status = 'CLOSED', reason_code = 'NOTHING_NEW', "
                                        + "finished_at = now()")
                        .update()))
                .isEqualTo(new Rejection(RESTRICT_VIOLATION, "provider_event_closed_from_quarantine"));

        assertThat(status("msg_1")).isEqualTo(status);
        if (status.equals("PROCESSED")) {
            expectCaptures(100_000);
        }
    }

    @Test
    void a_closed_event_keeps_the_reason_of_its_quarantine() {
        quarantine("msg_1", "not json");

        assertThat(Rejection.of(
                        () -> database.sql("UPDATE payments.provider_event SET status = 'CLOSED', reason_code = NULL")
                                .update()))
                .isEqualTo(new Rejection(CHECK_VIOLATION, "provider_event_reason_given"));
    }

    @Test
    void of_two_closings_at_the_same_moment_one_is_made() throws Exception {
        quarantine("msg_1", DOLLARS);

        Stream<CompletableFuture<Integer>> answers;
        // A row lock that the application never takes itself, so that both requests wait at the same place.
        try (var blocker = TestDatabase.connect(Role.SUPERUSER)) {
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("SELECT FROM payments.provider_event FOR SHARE");
            answers = Stream.of(answerTo("msg_1"), answerTo("msg_1"));
            LockWaits.awaitBlockedSessions(2);
            blocker.rollback();
        }

        assertThat(answers.map(CompletableFuture::join)).containsExactlyInAnyOrder(204, 409);
        assertThat(asSuperuser("SELECT 1 FROM audit.operator_action WHERE action = 'PROVIDER_EVENT_CLOSED'"))
                .hasSize(1);
    }

    /** The requeue was first, so the event is no longer the operator's to decide. */
    @Test
    void a_closing_waits_for_a_requeue_of_the_same_event_and_is_then_refused() {
        quarantine("msg_1", DOLLARS);

        var answer = transaction.execute(status -> {
            assertThat(inbox.requeue(eventId("msg_1"))).isTrue();
            var waiting = answerTo("msg_1");
            LockWaits.awaitOneBlockedSession();
            return waiting;
        });

        assertThat(answer.join()).isEqualTo(409);
        assertThat(status("msg_1")).isEqualTo("RECEIVED");
    }

    /** Nobody registered it, and the provider says that it was a test. */
    @Test
    void closing_takes_the_money_out_of_suspense_on_the_day_of_closing() {
        quarantine("msg_1", captured("pay_1", 100_000));

        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        assertThat(asSuperuser("""
                        SELECT r.accounting_date BETWEEN (r.posted_at AT TIME ZONE 'Asia/Bangkok')::date
                                                     AND (now() AT TIME ZONE 'Asia/Bangkok')::date AS today,
                               o.accounting_date::text AS original,
                               r.correlation_id = e.correlation_id AS same_correlation,
                               r.xmin = e.xmin AND u.xmin = e.xmin AS together, u.released_at IS NOT NULL AS released
                        FROM ledger.journal_entry r
                        JOIN ledger.journal_entry o ON o.source_id = r.source_id AND o.revision = 1
                        JOIN payments.unmatched_capture u ON u.id = r.source_id
                        CROSS JOIN payments.provider_event e
                        WHERE r.revision = 2"""))
                .singleElement()
                .satisfies(row -> assertThat(row.values()).containsExactly(true, "2026-12-01", true, true, true));
        list().expectBody().json("""
                        {"count": 0, "capturesInSuspense": [], "capturesNotInLedger": []}""");
        expectReleases(1);
    }

    /** The provider says that it happened in 2030. The same capture always has the same time, also an impossible one. */
    @Test
    void a_capture_with_an_impossible_time_is_taken_out_of_suspense_as_well() {
        quarantine("msg_1", captured("pay_1", 100_000).replace("2026-12-01", "2030-01-01"));
        assertThat(status("msg_1")).isEqualTo("QUARANTINED TIME_IN_FUTURE");

        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        expectReleases(1);
    }

    /** The customer was charged twice, and the provider has given the second charge back. */
    @Test
    void closing_a_second_charge_leaves_the_first_one_in_the_books() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        worker.processNext();
        quarantine("msg_2", captured("pay_1", 100_000).replace("T03:00", "T03:07"));

        close("msg_2", CLOSE_1000).expectStatus().isNoContent();

        expectCaptures(100_000);
        expectReleases(1);
    }

    /** One of them is only a duplicate. As long as the other one is open, nobody has decided about the money. */
    @Test
    void the_money_stays_in_suspense_until_the_last_event_about_it_is_closed() {
        deliver("msg_1", captured("pay_1", 100_000));
        quarantine("msg_2", captured("pay_1", 100_000));

        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        assertThat(openCaptures()).isEqualTo(1);
        list().expectBody().json("""
                        {"count": 1, "capturesInSuspense": [{"currency": "THB", "amountMinor": 100000}],
                         "events": [{"webhookId": "msg_2", "inSuspense": true}]}""");

        close("msg_2", CLOSE_1000).expectStatus().isNoContent();

        expectReleases(1);
    }

    /** A requeued event is open as well, although it is not in the list at the moment. */
    @Test
    void an_event_that_is_being_tried_again_keeps_the_money_in_suspense() {
        deliver("msg_1", captured("pay_1", 100_000));
        quarantine("msg_2", captured("pay_1", 100_000));
        assertThat(inbox.requeue(eventId("msg_2"))).isTrue();

        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        assertThat(status("msg_2")).isEqualTo("RECEIVED");
        expectSuspense(100_000);
    }

    /**
     * Both operators have read that the other event is open. If that was the moment to decide, both would leave the money
     * in suspense, and no event would point to it any more.
     */
    @Test
    void the_last_two_events_closed_at_the_same_moment_release_the_money_once() {
        deliver("msg_1", captured("pay_1", 100_000));
        quarantine("msg_2", captured("pay_1", 100_000));

        var answers = transaction.execute(status -> {
            suspense.lock("simpay", new EventFacts(null, "pay_1", null, null, null));
            var both = Stream.of(answerTo("msg_1"), answerTo("msg_2")).toList();
            LockWaits.awaitBlockedSessions(2);
            return both;
        });

        assertThat(answers.stream().map(CompletableFuture::join)).containsExactly(204, 204);
        expectReleases(1);
    }

    /** Other money has its own events. Each stays until somebody decides about it. */
    @ParameterizedTest
    @CsvSource({
        "pay_1, pay_2, 100000",
        "T03:00, T03:07, 100000",
        "100000, 90000, 90000",
        "'\"timestamp\"', '\"time\"', 100000",
        "pay_1, pay.1, 100000"
    })
    void closing_one_capture_does_not_touch_another(String one, String other, long remaining) {
        deliver("msg_1", captured("pay_1", 100_000));
        quarantine("msg_2", captured("pay_1", 100_000).replace(one, other));

        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        list().expectBody().json("""
                        {"events": [{"webhookId": "msg_2", "inSuspense": true}]}""");
        expectSuspense(remaining);
        expectReleases(1);
    }

    /** Suspense holds only baht. A report in dollars is never booked, so it neither holds this money nor lets it go. */
    @Test
    void a_report_in_another_currency_is_other_money() {
        deliver("msg_1", captured("pay_1", 100_000));
        quarantine("msg_2", DOLLARS);
        list().expectBody().json("""
                        {"capturesNotInLedger": [{"currency": "USD", "amountMinor": 100000}],
                         "events": [{"webhookId": "msg_1", "inSuspense": true},
                                    {"webhookId": "msg_2", "inSuspense": false, "captureClosed": false}]}""");

        close("msg_2", CLOSE_1000).expectStatus().isNoContent();

        list().expectBody().json("""
                        {"capturesInSuspense": [{"currency": "THB", "amountMinor": 100000}],
                         "events": [{"webhookId": "msg_1", "inSuspense": true}]}""");
        expectSuspense(100_000);
    }

    @Test
    void captures_without_a_readable_payment_are_closed_one_by_one() {
        deliver("msg_1", captured("pay.1", 100_000));
        quarantine("msg_2", captured("pay.1", 100_000));

        close("msg_2", CLOSE_1000).expectStatus().isNoContent();

        assertThat(database.sql("SELECT unreadable_in_event FROM payments.unmatched_capture WHERE released_at IS NULL")
                        .query(UUID.class)
                        .single())
                .isEqualTo(eventId("msg_1"));
        expectSuspense(100_000);
        expectReleases(1);
    }

    @Test
    void the_same_payment_id_at_another_provider_is_other_money() {
        deliver("msg_1", captured("pay_1", 100_000));
        deliver(
                "otherpay",
                SimpayWebhook.signed(
                        "msg_2",
                        Instant.now().getEpochSecond(),
                        captured("pay_1", 100_000).getBytes(UTF_8),
                        SimpayWebhook.OTHERPAY_SECRET));
        useUpAllAttempts();

        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        assertThat(database.sql("SELECT provider FROM payments.unmatched_capture WHERE released_at IS NULL")
                        .query(String.class)
                        .single())
                .isEqualTo("otherpay");
        expectSuspense(100_000);
        expectReleases(1);
    }

    /** A refund names the same payment, amount and time. It neither holds the captured money nor lets it go. */
    @ParameterizedTest
    @CsvSource({"msg_1, 0, 1", "msg_2, 100000, 0"})
    void an_event_that_is_no_capture_has_nothing_to_do_with_the_money(String closed, long inSuspense, int releases) {
        deliver("msg_1", captured("pay_1", 100_000));
        quarantine("msg_2", REFUND);

        close(closed, CLOSE_1000).expectStatus().isNoContent();

        assertThat(openCaptures()).isEqualTo(1 - releases);
        if (inSuspense > 0) {
            expectSuspense(inSuspense);
        }
        expectReleases(releases);
    }

    /** The money is with its payment. The second event is only a leftover. */
    @Test
    void closing_a_leftover_of_a_captured_payment_moves_nothing() {
        registerPayment("pay_1", 120_000);
        deliver("msg_1", captured("pay_1", 100_000));
        quarantine("msg_2", captured("pay_1", 100_000));
        acceptance.accept(eventId("msg_1"), 100_000, "the customer used a voucher", "operator");

        close("msg_2", CLOSE_1000).expectStatus().isNoContent();

        expectCaptures(100_000);
        expectReleases(1);
    }

    @Test
    void closing_waits_for_an_acceptance_of_the_same_money() {
        registerPayment("pay_1", 120_000);
        deliver("msg_1", captured("pay_1", 100_000));
        quarantine("msg_2", captured("pay_1", 100_000));

        var answer = transaction.execute(status -> {
            acceptance.accept(eventId("msg_1"), 100_000, "the customer used a voucher", "operator");
            var waiting = answerTo("msg_2");
            LockWaits.awaitOneBlockedSession();
            return waiting;
        });

        assertThat(answer.join()).isEqualTo(204);
        expectCaptures(100_000);
        expectReleases(1);
    }

    /** Another webhook about the same money is being quarantined, and that is not committed yet. */
    @Test
    void closing_sees_an_event_that_is_quarantined_at_the_same_moment() {
        registerPayment("pay_1", 120_000);
        quarantine("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000));
        var claim = inbox.claimNext().orElseThrow();
        var facts = EventReader.read(claim.body(), claim.receivedAt()).facts();

        var answer = transaction.execute(status -> {
            suspense.quarantine(claim, facts, Reason.AMOUNT_MISMATCH, null);
            var waiting = answerTo("msg_1");
            LockWaits.awaitOneBlockedSession();
            return waiting;
        });

        assertThat(answer.join()).isEqualTo(204);
        expectSuspense(100_000);
    }

    /**
     * The other way round: the decision is made, and a webhook that nobody has read yet does not bring the money back.
     * Its content is unknown until it is read, so it cannot keep the money in suspense. It becomes a late report.
     */
    @Test
    void an_event_that_is_read_during_the_closing_does_not_book_the_money_again() {
        registerPayment("pay_1", 120_000);
        quarantine("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000));

        var second = transaction.execute(status -> {
            closing.close(eventId("msg_1"), 100_000L, "never captured", "operator");
            var quarantining = CompletableFuture.supplyAsync(worker::processNext);
            LockWaits.awaitOneBlockedSession();
            return quarantining;
        });

        assertThat(second.join()).isTrue();
        assertThat(status("msg_2")).isEqualTo("QUARANTINED AMOUNT_MISMATCH");
        list().expectBody().json("""
                        {"events": [{"webhookId": "msg_2", "captureClosed": true}]}""");
        expectReleases(1);
    }

    @Test
    void if_the_commit_fails_nothing_is_saved_and_the_request_can_be_repeated() throws SQLException {
        quarantine("msg_1", captured("pay_1", 100_000));
        asOwner("""
                CREATE FUNCTION payments.fail_at_commit() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'simulated' USING ERRCODE = '40001'; END $$""");
        asOwner("""
                CREATE CONSTRAINT TRIGGER fail_at_commit AFTER UPDATE ON payments.unmatched_capture
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION payments.fail_at_commit()""");
        try {
            close("msg_1", CLOSE_1000).expectStatus().is5xxServerError();

            assertThat(status("msg_1")).startsWith("QUARANTINED");
            assertThat(openCaptures()).isEqualTo(1);
            assertThat(asSuperuser("SELECT 1 FROM audit.operator_action WHERE action = 'PROVIDER_EVENT_CLOSED'"))
                    .isEmpty();
        } finally {
            asOwner("DROP FUNCTION payments.fail_at_commit() CASCADE");
        }

        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        expectReleases(1);
    }

    /** A person has decided about this money. A late webhook does not bring it back, but it does not disappear either. */
    @Test
    void a_late_report_of_a_closed_capture_is_marked_and_not_booked() {
        quarantine("msg_1", captured("pay_1", 100_000));
        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        quarantine("msg_2", captured("pay_1", 100_000));

        list().expectBody().json("""
                        {"count": 1, "capturesInSuspense": [], "capturesNotInLedger": [], "unclear": 0,
                         "events": [{"webhookId": "msg_2", "inSuspense": false, "captureClosed": true}]}""");

        close("msg_2", CLOSE_1000).expectStatus().isNoContent();
        list().expectBody().json("{\"count\": 0}");
        expectReleases(1);
    }

    @ParameterizedTest
    @CsvSource({"T03:00, T03:07", "'\"timestamp\"', '\"time\"'"})
    void a_report_of_other_money_is_not_marked(String one, String other) {
        quarantine("msg_1", captured("pay_1", 100_000));
        close("msg_1", CLOSE_1000).expectStatus().isNoContent();

        quarantine("msg_2", captured("pay_1", 100_000).replace(one, other));

        list().expectBody().json("""
                        {"events": [{"webhookId": "msg_2", "inSuspense": true, "captureClosed": false}]}""");
        expectSuspense(100_000);
        expectReleases(1);
    }

    /** Its booking failed every time. That another capture of the payment was closed does not make it disappear. */
    @Test
    void money_that_could_not_be_booked_is_still_shown_beside_a_closed_capture() {
        quarantine("msg_1", captured("pay_1", 100_000));
        close("msg_1", CLOSE_1000).expectStatus().isNoContent();
        deliver("msg_2", captured("pay_1", 100_000).replace("T03:00", "T03:07"));
        var claim = inbox.claimNext().orElseThrow();
        inbox.quarantine(
                claim,
                EventReader.read(claim.body(), claim.receivedAt()).facts(),
                Reason.ATTEMPTS_EXHAUSTED,
                "simulated");

        list().expectBody().json("""
                        {"capturesNotInLedger": [{"currency": "THB", "amountMinor": 100000}],
                         "events": [{"inSuspense": false, "captureClosed": false}]}""");
        expectReleases(1);
    }

    /** The money is in the books, with its payment. Nobody has closed it. */
    @Test
    void a_leftover_of_a_captured_payment_is_not_marked() {
        registerPayment("pay_1", 120_000);
        deliver("msg_1", captured("pay_1", 100_000));
        quarantine("msg_2", captured("pay_1", 100_000));
        acceptance.accept(eventId("msg_1"), 100_000, "the customer used a voucher", "operator");

        list().expectBody().json("""
                        {"capturesNotInLedger": [],
                         "events": [{"webhookId": "msg_2", "inSuspense": false, "captureClosed": false}]}""");
        expectCaptures(100_000);
        expectReleases(1);
    }

    /**
     * Registering the payment is a newer decision than closing. The entry counts today: on the day of the capture, the
     * provider would owe us the money twice until the day of the closing.
     */
    @ParameterizedTest
    @CsvSource({"'\"timestamp\"', '\"timestamp\"'", "'\"timestamp\"', '\"time\"'"})
    void a_closed_capture_whose_payment_is_registered_after_all_counts_today(String one, String closed) {
        quarantine("msg_1", captured("pay_1", 100_000).replace(one, closed));
        close("msg_1", CLOSE_1000).expectStatus().isNoContent();
        closedOnTheTenth();
        registerPayment("pay_1", 100_000);

        deliver("msg_2", captured("pay_1", 100_000));
        worker.processNext();

        assertThat(status("msg_2")).isEqualTo("PROCESSED");
        assertThat(captureCountsToday()).isTrue();
        expectCaptures(100_000);
        expectReleases(1);
    }

    @Test
    void a_closed_capture_that_is_accepted_after_all_counts_today() {
        registerPayment("pay_1", 120_000);
        quarantine("msg_1", captured("pay_1", 100_000));
        close("msg_1", CLOSE_1000).expectStatus().isNoContent();
        closedOnTheTenth();
        quarantine("msg_2", captured("pay_1", 100_000));

        post("accept", eventId("msg_2"), CLOSE_1000).expectStatus().isNoContent();

        assertThat(captureCountsToday()).isTrue();
        expectCaptures(100_000);
        expectReleases(1);
    }

    /** Other money of the same payment was closed. That changes nothing for this capture. */
    @ParameterizedTest
    @CsvSource({"100000, 90000", "T03:00, T03:07"})
    void a_capture_that_was_never_in_suspense_counts_on_its_own_day(String one, String closed) {
        var body = captured("pay_1", 100_000).replace(one, closed);
        quarantine("msg_1", body);
        close("msg_1", CLOSE_1000.replace("100000", closed.equals("90000") ? "90000" : "100000"))
                .expectStatus()
                .isNoContent();
        registerPayment("pay_1", 100_000);

        deliver("msg_2", captured("pay_1", 100_000));
        worker.processNext();

        assertThat(captureCountsToday()).isFalse();
        expectCaptures(100_000);
        expectReleases(1);
    }

    private void quarantine(String webhookId, String body) {
        deliver(webhookId, body);
        useUpAllAttempts();
        assertThat(status(webhookId)).startsWith("QUARANTINED");
    }

    private void useUpAllAttempts() {
        for (var attempt = 1; attempt <= 10; attempt++) {
            while (worker.processNext()) {}
            makeEventsDue();
        }
    }

    private void makeEventsDue() {
        database.sql("UPDATE payments.provider_event SET next_attempt_at = now() WHERE status = 'RECEIVED'")
                .update();
    }

    /** What arrived and what was read from it, as text. */
    private String evidence() {
        return database.sql("""
                        SELECT string_agg(concat_ws('|', webhook_id, body, received_at, reason_code, event_type,
                                                    provider_payment_id, reported_amount_minor, reported_currency,
                                                    occurred_at), ' ' ORDER BY webhook_id)
                        FROM payments.provider_event""").query(String.class).single();
    }

    private void expectRefusal(String webhookId, String body, String code) {
        close(webhookId, body)
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo(code);
    }

    private ResponseSpec close(String webhookId, String body) {
        return post("close", eventId(webhookId), body);
    }

    private ResponseSpec post(String action, UUID event, String body) {
        return http.post()
                .uri("/api/v1/provider-events/{id}/" + action, event)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange();
    }

    private CompletableFuture<Integer> answerTo(String webhookId) {
        var event = eventId(webhookId);
        return CompletableFuture.supplyAsync(() ->
                post("close", event, CLOSE_1000).returnResult().getStatus().value());
    }

    private ResponseSpec list() {
        return http.get()
                .uri("/api/v1/provider-events?status=QUARANTINED")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange();
    }

    private boolean captureCountsToday() {
        return database.sql("""
                        SELECT accounting_date BETWEEN (posted_at AT TIME ZONE 'Asia/Bangkok')::date
                                                   AND (now() AT TIME ZONE 'Asia/Bangkok')::date
                        FROM ledger.journal_entry WHERE posting_type = 'PAYMENT_CAPTURE'""").query(Boolean.class).single();
    }

    /**
     * Moves the closing to another day than the capture that follows it. Otherwise a capture dated on the day of the
     * closing would look as if it counted today.
     */
    private static void closedOnTheTenth() {
        asSuperuser("""
                SET session_replication_role = replica;
                UPDATE ledger.journal_entry
                SET accounting_date = '2026-12-10', posted_at = '2026-12-10T12:00+07', effective_at = '2026-12-10T12:00+07'
                WHERE posting_type = 'UNMATCHED_CAPTURE' AND revision = 2""");
    }

    private long openCaptures() {
        return database.sql("SELECT count(*) FROM payments.unmatched_capture WHERE released_at IS NULL")
                .query(Long.class)
                .single();
    }

    private UUID eventId(String webhookId) {
        return database.sql("SELECT id FROM payments.provider_event WHERE webhook_id = ?")
                .param(webhookId)
                .query(UUID.class)
                .single();
    }

    private String status(String webhookId) {
        return database.sql(
                        "SELECT concat_ws(' ', status, reason_code) FROM payments.provider_event WHERE webhook_id = ?")
                .param(webhookId)
                .query(String.class)
                .single();
    }

    private static void asOwner(String statement) throws SQLException {
        try (var owner = TestDatabase.connect(Role.OWNER);
                var command = owner.createStatement()) {
            command.execute(statement);
        }
    }
}
