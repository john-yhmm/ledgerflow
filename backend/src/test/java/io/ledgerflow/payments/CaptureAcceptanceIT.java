package io.ledgerflow.payments;

import static io.ledgerflow.testing.Rejection.NOT_NULL_VIOLATION;
import static io.ledgerflow.testing.Rejection.RESTRICT_VIOLATION;
import static io.ledgerflow.testing.SimpayWebhook.captured;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.payments.EventReader.Understood;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;
import org.springframework.transaction.support.TransactionTemplate;

/** THB 1,000.00 was registered and the provider captured 900.00. An operator decides that this is the payment. */
class CaptureAcceptanceIT extends DatabaseTest {

    private static final String ACCEPT_900 = "{\"amountMinor\": 90000, \"reason\": \"the customer used a voucher\"}";

    @Autowired
    InboxWorker worker;

    @Autowired
    Inbox inbox;

    @Autowired
    EventProcessor processor;

    @Autowired
    CaptureAcceptance acceptance;

    @Autowired
    Suspense suspense;

    @Autowired
    Payments payments;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    JdbcClient database;

    @Test
    void the_payment_is_captured_with_the_amount_that_really_arrived() {
        var payment = registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));

        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        http.get()
                .uri("/api/v1/payments/{id}", payment)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectBody()
                .json("""
                        {"amountMinor": 100000, "capturedAmountMinor": 90000, "status": "CAPTURED"}""");
        assertThat(database.sql("SELECT payload::jsonb #>> '{data,amountMinor}' FROM messaging.outbox_event")
                        .query(String.class)
                        .single())
                .isEqualTo("90000");
        assertThat(status("msg_1")).isEqualTo("PROCESSED");
        expectCaptures(90_000);
        expectReleases(1);
    }

    @Test
    void everything_happens_in_one_transaction_and_is_audited() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));

        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        assertThat(asSuperuser("""
                        SELECT operator || ' ' || (subject_id = (SELECT id FROM payments.provider_event)) || ' ' || reason
                               AS action
                        FROM audit.operator_action WHERE action = 'CAPTURE_ACCEPTED'"""))
                .extracting(row -> row.get("action"))
                .containsExactly("operator true the customer used a voucher");
        assertThat(asSuperuser("""
                        SELECT xmin::text FROM payments.payment
                        UNION SELECT xmin::text FROM payments.provider_event
                        UNION SELECT xmin::text FROM payments.unmatched_capture
                        UNION SELECT xmin::text FROM ledger.journal_entry WHERE (posting_type, revision) <> ('UNMATCHED_CAPTURE', 1)
                        UNION SELECT xmin::text FROM messaging.outbox_event
                        UNION SELECT xmin::text FROM audit.operator_action WHERE action = 'CAPTURE_ACCEPTED'""")).hasSize(1);
        assertThat(database.sql("""
                                SELECT correlation_id FROM payments.provider_event
                                UNION SELECT correlation_id FROM ledger.journal_entry
                                UNION SELECT correlation_id FROM messaging.outbox_event""").query(UUID.class).list()).hasSize(1);
        expectCaptures(90_000);
        expectReleases(1);
    }

    /** The operator has to write the amount down, so that nobody accepts something without looking at it. */
    @Test
    void another_amount_than_the_reported_one_is_refused() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));

        expectRefusal("msg_1", ACCEPT_900.replace("90000", "100000"), "AMOUNT_NOT_CONFIRMED");

        assertThat(status("msg_1")).isEqualTo("QUARANTINED AMOUNT_MISMATCH");
        expectSuspense(90_000);
    }

    @Test
    void the_same_request_again_is_refused() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        expectRefusal("msg_1", ACCEPT_900, "EVENT_NOT_QUARANTINED");

        expectCaptures(90_000);
        expectReleases(1);
    }

    @Test
    void of_two_acceptances_at_the_same_moment_one_is_made() throws Exception {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));

        Stream<CompletableFuture<Integer>> answers;
        try (var blocker = TestDatabase.connect(Role.SUPERUSER)) {
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("SELECT FROM payments.provider_event FOR SHARE");
            answers = Stream.of(answerTo("msg_1"), answerTo("msg_1"));
            LockWaits.awaitBlockedSessions(2);
            blocker.rollback();
        }

        assertThat(answers.map(CompletableFuture::join)).containsExactlyInAnyOrder(204, 409);
        expectCaptures(90_000);
        expectReleases(1);
    }

    /** In another order, a worker and an acceptance would each wait for what the other one holds. */
    @Test
    void an_acceptance_that_waits_for_the_reports_does_not_hold_the_payment_yet() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));

        var answer = transaction.execute(status -> {
            suspense.lock("simpay", new EventFacts(null, "pay_1", null, null, null));
            var waiting = answerTo("msg_1");
            LockWaits.awaitOneBlockedSession();
            assertThat(payments.findByProviderAndProviderPaymentId("simpay", "pay_1"))
                    .isPresent();
            return waiting;
        });

        assertThat(answer.join()).isEqualTo(204);
        expectCaptures(90_000);
        expectReleases(1);
    }

    /** Events from before the suspense account, or whose booking failed. There is nothing to release. */
    @Test
    void money_that_was_never_booked_to_suspense_can_be_accepted() {
        registerPayment("pay_1", 100_000);
        storeWithoutBooking("'2026-12-01T03:00:00Z'");

        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        expectCaptures(90_000);
    }

    /** Older events were stored without their time. A requeue reads it again. */
    @Test
    void an_event_without_its_time_has_to_be_requeued_first() {
        registerPayment("pay_1", 100_000);
        storeWithoutBooking("NULL");

        expectRefusal("msg_1", ACCEPT_900, "EVENT_CANNOT_BE_ACCEPTED");

        post("/api/v1/provider-events/{id}/requeue", eventId("msg_1"), "{\"reason\": \"read again\"}")
                .expectStatus()
                .isNoContent();
        worker.processNext();
        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        expectCaptures(90_000);
        expectReleases(1);
    }

    /** Both are 900.00, so only the time tells that the second one is other money. */
    @Test
    void accepting_one_of_two_captures_does_not_hide_the_other() {
        registerPayment("pay_1", 100_000);
        storeWithoutBooking("'2026-12-01T03:00:00Z'");
        asSuperuser("""
                INSERT INTO payments.provider_event
                    (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id, status, reason_code,
                     finished_at, event_type, provider_payment_id, reported_amount_minor, reported_currency, occurred_at)
                SELECT gen_random_uuid(), provider, 'msg_2', '', sent_at, signature, key_id, gen_random_uuid(), status,
                       reason_code, finished_at, event_type, provider_payment_id, reported_amount_minor,
                       reported_currency, occurred_at + interval '5 minutes'
                FROM payments.provider_event""");

        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        http.get()
                .uri("/api/v1/provider-events?status=QUARANTINED")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectBody()
                .json("""
                        {"capturesNotInLedger": [{"currency": "THB", "amountMinor": 90000}]}""");
        expectCaptures(90_000);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "captured_amount_minor = 100000",
                "captured_at = now()",
                "status = 'PENDING', captured_at = NULL, captured_amount_minor = NULL"
            })
    void what_was_captured_is_decided_once(String change) {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        assertThat(Rejection.of(() ->
                        database.sql("UPDATE payments.payment SET " + change).update()))
                .isEqualTo(new Rejection(RESTRICT_VIOLATION, "payment_captured_once"));

        expectCaptures(90_000);
        expectReleases(1);
    }

    /** The requeue was first, so the event is no longer the operator's to decide. */
    @Test
    void an_acceptance_waits_for_a_requeue_of_the_same_event_and_is_then_refused() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));

        var answer = transaction.execute(status -> {
            assertThat(inbox.requeue(eventId("msg_1"))).isTrue();
            var waiting = answerTo("msg_1");
            LockWaits.awaitOneBlockedSession();
            return waiting;
        });

        assertThat(answer.join()).isEqualTo(409);
        assertThat(status("msg_1")).isEqualTo("RECEIVED");
        expectSuspense(90_000);
    }

    @Test
    void the_accepted_money_is_not_booked_again_when_a_report_has_no_time() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        quarantine("msg_2", captured("pay_1", 90_000).replace("timestamp", "time"));

        expectCaptures(90_000);
        expectReleases(1);
    }

    /** The provider sent the right amount in the meantime. The 900.00 are other money then. */
    @Test
    void a_payment_that_is_captured_already_accepts_nothing_more() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        deliver("msg_2", captured("pay_1", 100_000).replace("T03:00", "T04:00"));
        worker.processNext();

        expectRefusal("msg_1", ACCEPT_900, "PAYMENT_ALREADY_CAPTURED");

        expectCaptures(100_000);
        expectSuspense(90_000);
    }

    @Test
    void an_acceptance_waits_for_a_capture_that_is_being_processed() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        deliver("msg_2", captured("pay_1", 100_000).replace("T03:00", "T04:00"));
        var claim = inbox.claimNext().orElseThrow();

        var answer = transaction.execute(status -> {
            processor.process(claim, (Understood) EventReader.read(claim.body(), claim.receivedAt()));
            var waiting = answerTo("msg_1");
            LockWaits.awaitOneBlockedSession();
            return waiting;
        });

        assertThat(answer.join()).isEqualTo(409);
        expectCaptures(100_000);
        expectSuspense(90_000);
    }

    @ParameterizedTest
    @CsvSource({
        "THB, USD, AMOUNT_MISMATCH, 0",
        "'\"timestamp\"', '\"time\"', TIME_INVALID, 90000",
        "pay_1, pay.1, PAYMENT_ID_INVALID, 90000"
    })
    void only_a_clear_report_in_baht_can_be_accepted(String good, String bad, String reason, long suspense) {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000).replace(good, bad));

        expectRefusal("msg_1", ACCEPT_900, "EVENT_CANNOT_BE_ACCEPTED");

        assertThat(status("msg_1")).isEqualTo("QUARANTINED " + reason);
        if (suspense > 0) {
            expectSuspense(suspense);
        }
    }

    @Test
    void a_second_capture_cannot_be_accepted() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        worker.processNext();
        quarantine("msg_2", captured("pay_1", 100_000).replace("T03:00", "T03:07"));

        expectRefusal("msg_2", ACCEPT_900.replace("90000", "100000"), "EVENT_CANNOT_BE_ACCEPTED");

        expectCaptures(100_000);
        expectSuspense(100_000);
    }

    @Test
    void an_unknown_event_is_not_found() {
        accept(UUID.randomUUID(), ACCEPT_900)
                .expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("EVENT_NOT_FOUND");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"reason\": \"x\"}",
                "{\"amountMinor\": 90000}",
                "{\"amountMinor\": 90000, \"reason\": \" \"}",
                "{\"amountMinor\": 90000.5, \"reason\": \"x\"}",
                "{\"amountMinor\": \"90000\", \"reason\": \"x\"}"
            })
    void amount_and_reason_are_required(String body) {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));

        accept("msg_1", body).expectStatus().isBadRequest();

        expectSuspense(90_000);
    }

    @Test
    void an_acceptance_is_refused_without_credentials() {
        http.post()
                .uri("/api/v1/provider-events/{id}/accept", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ACCEPT_900)
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    @Test
    void without_an_audit_row_nothing_changes() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));

        assertThat(Rejection.of(() -> acceptance.accept(eventId("msg_1"), 90_000, "no operator", null))
                        .sqlState())
                .isEqualTo(NOT_NULL_VIOLATION);

        assertThat(status("msg_1")).isEqualTo("QUARANTINED AMOUNT_MISMATCH");
        expectSuspense(90_000);
    }

    @Test
    void if_the_commit_fails_nothing_is_saved_and_the_request_can_be_repeated() throws SQLException {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        asOwner("""
                CREATE FUNCTION payments.fail_at_commit() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'simulated' USING ERRCODE = '40001'; END $$""");
        asOwner("""
                CREATE CONSTRAINT TRIGGER fail_at_commit AFTER UPDATE ON payments.payment
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION payments.fail_at_commit()""");
        try {
            accept("msg_1", ACCEPT_900).expectStatus().is5xxServerError();

            assertThat(status("msg_1")).isEqualTo("QUARANTINED AMOUNT_MISMATCH");
        } finally {
            asOwner("DROP FUNCTION payments.fail_at_commit() CASCADE");
        }

        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        expectCaptures(90_000);
        expectReleases(1);
    }

    /** The other webhook for the accepted capture is now a plain repetition. A requeue clears it away. */
    @Test
    void further_reports_of_the_accepted_capture_are_repetitions() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        quarantine("msg_2", captured("pay_1", 90_000));
        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        post("/api/v1/provider-events/{id}/requeue", eventId("msg_2"), "{\"reason\": \"same capture\"}")
                .expectStatus()
                .isNoContent();
        worker.processNext();

        assertThat(status("msg_2")).isEqualTo("IGNORED NOTHING_NEW");
        expectCaptures(90_000);
        expectReleases(1);
    }

    @Test
    void after_an_acceptance_the_list_has_no_money_left_to_show() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        quarantine("msg_2", captured("pay_1", 90_000));

        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        http.get()
                .uri("/api/v1/provider-events?status=QUARANTINED")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectBody()
                .json("""
                        {"count": 1, "capturesInSuspense": [], "capturesNotInLedger": [],
                         "events": [{"webhookId": "msg_2", "paymentStatus": "CAPTURED", "inSuspense": false}]}""");
        expectCaptures(90_000);
        expectReleases(1);
    }

    /** The registered amount is no longer what later reports are compared with. */
    @Test
    void a_later_capture_of_the_registered_amount_is_other_money() {
        registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        quarantine("msg_2", captured("pay_1", 100_000).replace("T03:00", "T05:00"));

        assertThat(status("msg_2")).isEqualTo("QUARANTINED AMOUNT_MISMATCH");
        expectCaptures(90_000);
        expectSuspense(100_000);
        expectReleases(1);
    }

    @Test
    void the_entry_of_an_accepted_capture_is_corrected_to_the_accepted_amount() {
        var payment = registerPayment("pay_1", 100_000);
        quarantine("msg_1", captured("pay_1", 90_000));
        accept("msg_1", ACCEPT_900).expectStatus().isNoContent();

        var correct = "{\"reason\": \"accounts were swapped\"}";
        post("/api/v1/payments/{id}/capture-entry/correct", payment, correct)
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT);
        asSuperuser("""
                SET session_replication_role = replica;
                UPDATE ledger.journal_line SET side = CASE side WHEN 'D' THEN 'C' ELSE 'D' END
                WHERE entry_id = (SELECT id FROM ledger.journal_entry WHERE posting_type = 'PAYMENT_CAPTURE')""");
        post("/api/v1/payments/{id}/capture-entry/correct", payment, correct)
                .expectStatus()
                .isNoContent();

        expectCaptures(90_000);
        expectReleases(1);
        expectCorrections(1);
    }

    /** A quarantined event as an older version left it: without a row in unmatched_capture. */
    private void storeWithoutBooking(String occurredAt) {
        deliver("msg_1", captured("pay_1", 90_000));
        asSuperuser("""
                UPDATE payments.provider_event
                SET status = 'QUARANTINED', reason_code = 'AMOUNT_MISMATCH', attempts = 1, finished_at = now(),
                    event_type = 'payment.captured', provider_payment_id = 'pay_1', reported_amount_minor = 90000,
                    reported_currency = 'THB', occurred_at = %s""".formatted(occurredAt));
    }

    private void quarantine(String webhookId, String body) {
        deliver(webhookId, body);
        worker.processNext();
        assertThat(status(webhookId)).startsWith("QUARANTINED");
    }

    private void expectRefusal(String webhookId, String body, String code) {
        accept(webhookId, body)
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo(code);
    }

    private ResponseSpec accept(String webhookId, String body) {
        return accept(eventId(webhookId), body);
    }

    private ResponseSpec accept(UUID event, String body) {
        return post("/api/v1/provider-events/{id}/accept", event, body);
    }

    private ResponseSpec post(String uri, UUID id, String body) {
        return http.post()
                .uri(uri, id)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange();
    }

    private CompletableFuture<Integer> answerTo(String webhookId) {
        var event = eventId(webhookId);
        return CompletableFuture.supplyAsync(
                () -> accept(event, ACCEPT_900).returnResult().getStatus().value());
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
