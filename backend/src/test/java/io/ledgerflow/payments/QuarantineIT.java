package io.ledgerflow.payments;

import static io.ledgerflow.testing.SimpayWebhook.authorized;
import static io.ledgerflow.testing.SimpayWebhook.captured;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import io.ledgerflow.testing.DatabaseTest;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;

class QuarantineIT extends DatabaseTest {

    @Autowired
    InboxWorker worker;

    @Autowired
    Inbox inbox;

    @Autowired
    JdbcClient database;

    @ParameterizedTest(name = "{0} -> {1}: {2}")
    @CsvSource(
            delimiter = '|',
            value = {
                "100000     | 100001      | AMOUNT_MISMATCH",
                "THB        | USD         | AMOUNT_MISMATCH",
                "100000     | 100000.99   | AMOUNT_INVALID",
                "{\"type\"  | {{\"type\"  | UNREADABLE",
                "pay_1      | \\u0000     | PAYMENT_ID_INVALID",
                "2026       | 2926        | TIME_IN_FUTURE"
            })
    void an_event_that_retrying_cannot_repair_is_quarantined_at_once(String good, String bad, String reason) {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000).replace(good, bad));

        worker.processNext();

        assertThat(database.sql("SELECT status || ' ' || reason_code || ' ' || attempts FROM payments.provider_event")
                        .query(String.class)
                        .single())
                .isEqualTo("QUARANTINED " + reason + " 1");
        assertThat(worker.processNext()).as("not tried again").isFalse();
        assertThat(database.sql("SELECT status FROM payments.payment")
                        .query(String.class)
                        .single())
                .isEqualTo("PENDING");
        // The check after each test expects an empty ledger.
    }

    @Test
    void a_type_we_do_not_handle_is_ignored() {
        deliver("msg_1", "{\"type\": \"customer.created\"}");

        worker.processNext();

        assertThat(database.sql("SELECT status || ' ' || reason_code FROM payments.provider_event")
                        .query(String.class)
                        .single())
                .isEqualTo("IGNORED UNKNOWN_TYPE");
    }

    @Test
    void an_event_whose_payment_never_appears_is_quarantined_after_ten_attempts() {
        deliver("msg_1", captured("pay_1", 100_000));

        useUpAllAttempts();

        assertThat(database.sql("""
                                SELECT status || ' ' || reason_code || ' ' || last_error || ' ' || attempts
                                FROM payments.provider_event""").query(String.class).single())
                .isEqualTo("QUARANTINED ATTEMPTS_EXHAUSTED PAYMENT_NOT_REGISTERED 10");
    }

    @Test
    void the_list_shows_what_is_quarantined_and_how_much_money_it_is_about() {
        registerPayment("pay_1", 100_000);
        registerPayment("pay_2", 5_000);
        deliver("msg_1", captured("pay_1", 100_001));
        // The same capture under another id is the same money and must not be counted twice.
        deliver("msg_2", captured("pay_1", 100_001));
        deliver("msg_3", captured("pay_2", 7_000));
        deliver("msg_4", captured("pay_2", 5_000).replace("THB", "USD"));
        deliver("msg_5", captured("pay_2", 5_000).replace("5000", "50.00"));
        deliver("msg_6", "not JSON");
        deliver("msg_7", authorized("pay_2"));
        while (worker.processNext()) {}

        list().expectStatus().isOk().expectBody().json("""
                        {"count": 6,
                         "reportedCaptures": [{"currency": "THB", "amountMinor": 107001},
                                              {"currency": "USD", "amountMinor": 5000}],
                         "withoutReadableAmount": 2,
                         "events": [
                           {"provider": "simpay", "webhookId": "msg_1", "reasonCode": "AMOUNT_MISMATCH",
                            "eventType": "payment.captured", "providerPaymentId": "pay_1",
                            "reportedAmountMinor": 100001, "reportedCurrency": "THB", "attempts": 1},
                           {"webhookId": "msg_2"}, {"webhookId": "msg_3"}, {"webhookId": "msg_4"},
                           {"webhookId": "msg_5", "reasonCode": "AMOUNT_INVALID", "reportedAmountMinor": null},
                           {"webhookId": "msg_6", "reasonCode": "UNREADABLE", "eventType": null}]}""");
    }

    @Test
    void the_list_is_limited_but_the_total_is_not() {
        IntStream.rangeClosed(1, 101)
                .forEach(number -> database.sql("""
                        INSERT INTO payments.provider_event
                            (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id)
                        VALUES (gen_random_uuid(), 'simpay', ?, '', now(), 'v1,x', 'x', gen_random_uuid())""").param("msg_" + number).update());
        database.sql("""
                        UPDATE payments.provider_event
                        SET status = 'QUARANTINED', reason_code = 'AMOUNT_MISMATCH', finished_at = now(),
                            event_type = 'payment.captured', provider_payment_id = webhook_id,
                            reported_amount_minor = 1, reported_currency = 'THB'""").update();

        list().expectBody()
                .jsonPath("$.count")
                .isEqualTo(101)
                .jsonPath("$.events.length()")
                .isEqualTo(100)
                .jsonPath("$.reportedCaptures[0].amountMinor")
                .isEqualTo(101);
    }

    @Test
    void an_empty_quarantine_is_shown_as_empty() {
        list().expectStatus()
                .isOk()
                .expectBody()
                .json(
                        "{\"count\": 0, \"reportedCaptures\": [], \"withoutReadableAmount\": 0, \"events\": []}",
                        JsonCompareMode.STRICT);
    }

    @Test
    void a_requeued_event_is_captured_once_and_the_reason_is_recorded() {
        deliver("msg_1", captured("pay_1", 100_000));
        useUpAllAttempts();
        registerPayment("pay_1", 100_000);

        requeue(eventId(), "{\"reason\": \"payment was registered late\"}")
                .expectStatus()
                .isNoContent();
        worker.processNext();

        expectCaptures(100_000);
        assertThat(database.sql(
                                "SELECT status || ' ' || attempts || ' of ' || attempt_limit FROM payments.provider_event")
                        .query(String.class)
                        .single())
                .isEqualTo("PROCESSED 11 of 20");
        assertThat(database.sql("""
                                SELECT operator, subject_id, reason FROM audit.operator_action
                                WHERE action = 'PROVIDER_EVENT_REQUEUED'""").query().singleRow())
                .containsEntry("operator", "operator")
                .containsEntry("subject_id", eventId())
                .containsEntry("reason", "payment was registered late");
    }

    @Test
    void a_late_failure_from_before_the_requeue_has_no_effect() {
        deliver("msg_1", captured("pay_1", 100_000));
        for (var attempt = 1; attempt <= 9; attempt++) {
            worker.processNext();
            makeEventsDue();
        }
        var tenth = inbox.claimNext().orElseThrow();
        makeEventsDue();
        worker.processNext(); // beyond the limit, so quarantined
        requeue(eventId(), "{\"reason\": \"try again\"}").expectStatus().isNoContent();

        assertThat(inbox.recordFailure(tenth, EventFacts.NONE, "LATE")).isFalse();

        assertThat(database.sql("SELECT status FROM payments.provider_event")
                        .query(String.class)
                        .single())
                .isEqualTo("RECEIVED");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"reason\": null}",
                "{\"reason\": \"\"}",
                "{\"reason\": \"  \"}",
                "{\"reason\": \"\\u0000\"}"
            })
    void a_requeue_needs_a_reason(String body) {
        quarantineOne();

        requeue(eventId(), body).expectStatus().isBadRequest();

        assertThat(auditedRequeues()).isZero();
        assertThat(worker.processNext()).isFalse();
    }

    @Test
    void only_quarantined_events_can_be_requeued() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        requeue(eventId(), "{\"reason\": \"still waiting\"}")
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("EVENT_NOT_QUARANTINED");
        worker.processNext();
        requeue(eventId(), "{\"reason\": \"already processed\"}").expectStatus().isEqualTo(HttpStatus.CONFLICT);
        requeue(UUID.randomUUID(), "{\"reason\": \"does not exist\"}")
                .expectStatus()
                .isNotFound();

        expectCaptures(100_000);
        assertThat(auditedRequeues()).isZero();
    }

    @Test
    void two_requeues_at_once_count_as_one() {
        quarantineOne();
        var id = eventId();

        var answers = Stream.of("first", "second")
                .map(reason -> CompletableFuture.supplyAsync(() -> requeue(id, "{\"reason\": \"" + reason + "\"}")
                        .returnResult()
                        .getStatus()
                        .value()))
                .toList()
                .stream()
                .map(CompletableFuture::join);

        assertThat(answers).containsExactlyInAnyOrder(204, 409);
        assertThat(auditedRequeues()).isEqualTo(1);
    }

    @Test
    void both_endpoints_are_refused_without_credentials() {
        http.get()
                .uri("/api/v1/provider-events?status=QUARANTINED")
                .exchange()
                .expectStatus()
                .isUnauthorized();
        http.post()
                .uri("/api/v1/provider-events/" + UUID.randomUUID() + "/requeue")
                .contentType(APPLICATION_JSON)
                .body("{\"reason\": \"x\"}")
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    private void quarantineOne() {
        deliver("msg_1", "not JSON");
        worker.processNext();
    }

    private void useUpAllAttempts() {
        for (var attempt = 1; attempt <= 10; attempt++) {
            assertThat(worker.processNext()).isTrue();
            makeEventsDue();
        }
        assertThat(worker.processNext()).isFalse();
    }

    private void makeEventsDue() {
        database.sql("UPDATE payments.provider_event SET next_attempt_at = now()")
                .update();
    }

    private UUID eventId() {
        return database.sql("SELECT id FROM payments.provider_event")
                .query(UUID.class)
                .single();
    }

    private long auditedRequeues() {
        return database.sql("SELECT count(*) FROM audit.operator_action WHERE action = 'PROVIDER_EVENT_REQUEUED'")
                .query(Long.class)
                .single();
    }

    private ResponseSpec list() {
        return http.get()
                .uri("/api/v1/provider-events?status=QUARANTINED")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange();
    }

    private ResponseSpec requeue(UUID id, String body) {
        return http.post()
                .uri("/api/v1/provider-events/" + id + "/requeue")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(APPLICATION_JSON)
                .body(body)
                .exchange();
    }
}
