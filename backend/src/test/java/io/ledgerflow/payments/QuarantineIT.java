package io.ledgerflow.payments;

import static io.ledgerflow.testing.SimpayWebhook.authorized;
import static io.ledgerflow.testing.SimpayWebhook.captured;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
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
                "100000     | 100001      | AMOUNT_MISMATCH    | 100001",
                "THB        | USD         | AMOUNT_MISMATCH    |",
                "100000     | 100000.99   | AMOUNT_INVALID     |",
                "{\"type\"  | {{\"type\"  | UNREADABLE         |",
                "pay_1      | \\u0000     | PAYMENT_ID_INVALID | 100000",
                "2026       | 2926        | TIME_IN_FUTURE     | 100000",
                "2026       | 1970        | TIME_BEFORE_BOOKS  | 100000"
            })
    void an_event_that_retrying_cannot_repair_is_quarantined_at_once(
            String good, String bad, String reason, Long suspense) {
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
        if (suspense != null) {
            expectSuspense(suspense);
        }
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
        expectSuspense(100_000);
    }

    @Test
    void the_list_shows_what_is_quarantined_and_how_much_money_is_not_in_the_ledger() {
        var payment = registerPayment("pay_1", 100_000);
        registerPayment("pay_2", 5_000);
        deliver("msg_1", captured("pay_1", 100_001));
        // The same capture under another id is the same money and must not be counted twice.
        deliver("msg_2", captured("pay_1", 100_001));
        deliver("msg_3", captured("pay_2", 7_000));
        deliver("msg_4", captured("pay_2", 5_000).replace("THB", "USD"));
        deliver("msg_4b", captured("pay_2", 5_000).replace("THB", "USD"));
        deliver("msg_5", captured("pay_2", 5_000).replace("5000", "50.00"));
        deliver("msg_6", "not JSON");
        deliver("msg_7", authorized("pay_2"));
        while (worker.processNext()) {}

        list().expectStatus().isOk().expectBody().json("""
                        {"count": 7,
                         "capturesInSuspense": [{"currency": "THB", "amountMinor": 107001}],
                         "capturesNotInLedger": [{"currency": "USD", "amountMinor": 5000}],
                         "unclear": 2,
                         "events": [
                           {"provider": "simpay", "webhookId": "msg_1", "reasonCode": "AMOUNT_MISMATCH",
                            "eventType": "payment.captured", "providerPaymentId": "pay_1",
                            "reportedAmountMinor": 100001, "reportedCurrency": "THB", "attempts": 1,
                            "occurredAt": "2026-12-01T03:00:00Z", "paymentStatus": "PENDING",
                            "registeredAmountMinor": 100000, "paymentId": "%s"},
                           {"webhookId": "msg_2"}, {"webhookId": "msg_3"}, {"webhookId": "msg_4"},
                           {"webhookId": "msg_4b"},
                           {"webhookId": "msg_5", "reasonCode": "AMOUNT_INVALID", "reportedAmountMinor": null},
                           {"webhookId": "msg_6", "reasonCode": "UNREADABLE", "eventType": null,
                            "paymentStatus": null}]}""".formatted(payment));
        expectSuspense(100_001, 7_000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"THB", "USD"})
    void different_payments_without_a_readable_id_are_not_mistaken_for_one(String currency) {
        deliver("msg_1", captured("pay.1", 50_000).replace("THB", currency));
        deliver("msg_2", captured("pay.2", 50_000).replace("THB", currency));
        while (worker.processNext()) {}

        expectTwiceFiftyThousand(currency);
    }

    @Test
    void the_same_payment_id_at_two_providers_is_money_twice() {
        deliver("msg_1", captured("pay_1", 100_000).replace("THB", "USD"));
        deliver(
                "otherpay",
                SimpayWebhook.signed(
                        "msg_1",
                        Instant.now().getEpochSecond(),
                        captured("pay_1", 100_000).replace("THB", "USD").getBytes(UTF_8),
                        SimpayWebhook.OTHERPAY_SECRET));
        // Nobody registers these payments.
        for (var attempt = 1; attempt <= 10; attempt++) {
            while (worker.processNext()) {}
            makeEventsDue();
        }

        expectNotInLedger("200000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"THB", "USD"})
    void two_captures_of_one_payment_at_different_times_are_money_twice(String currency) {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 50_000).replace("THB", currency));
        deliver("msg_2", captured("pay_1", 50_000).replace("T03:00", "T03:05").replace("THB", currency));
        while (worker.processNext()) {}

        expectTwiceFiftyThousand(currency);
    }

    @Test
    void money_that_was_posted_after_all_is_no_longer_counted() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000).replace("timestamp", "time"));
        worker.processNext();
        expectInSuspense("100000");

        // The provider sends it again, this time complete.
        deliver("msg_2", captured("pay_1", 100_000));
        worker.processNext();

        expectCaptures(100_000);
        list().expectBody()
                .jsonPath("$.count")
                .isEqualTo(1)
                .jsonPath("$.events[0].paymentStatus")
                .isEqualTo("CAPTURED")
                .jsonPath("$.capturesInSuspense")
                .isEmpty()
                .jsonPath("$.capturesNotInLedger")
                .isEmpty();
        expectReleases(1);
    }

    @Test
    void a_second_capture_is_counted_although_the_first_one_is_in_the_ledger() {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        deliver("msg_2", captured("pay_1", 100_000).replace("T03:00", "T03:07"));
        while (worker.processNext()) {}

        expectCaptures(100_000);
        expectInSuspense("100000");
        expectSuspense(100_000);
    }

    @Test
    void an_event_type_we_cannot_book_is_quarantined_if_it_carries_money() {
        deliver("msg_1", captured("pay_1", 100_000).replace("captured", "refunded"));
        worker.processNext();

        // Its direction is unknown, so it is pointed out and not added to the captures.
        list().expectBody().json("""
                        {"count": 1, "capturesNotInLedger": [], "unclear": 1,
                         "events": [{"reasonCode": "TYPE_NOT_SUPPORTED", "eventType": "payment.refunded",
                                     "reportedAmountMinor": 100000}]}""");
    }

    @Test
    void an_amount_in_an_event_that_is_not_a_capture_is_not_counted() {
        deliver(
                "msg_1",
                authorized("pay_1")
                        .replace("\"pay_1\"", "\"pay_1\", \"amountMinor\": 100000, \"currency\": \"THB\"")
                        .replace("timestamp", "time"));
        worker.processNext();

        list().expectBody()
                .json(
                        "{\"count\": 1, \"capturesNotInLedger\": [], \"unclear\": 0, \"events\": [{\"reasonCode\": \"TIME_INVALID\"}]}");
    }

    /** One absurd number must not take away the view of everything else. */
    @Test
    void the_sum_may_be_larger_than_64_bits() {
        deliver("msg_1", captured("pay.1", Long.MAX_VALUE));
        deliver("msg_2", captured("pay.2", 100_000));
        while (worker.processNext()) {}

        expectInSuspense("9223372036854875807");
        http.get()
                .uri("/api/v1/ledger/trial-balance")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.totalDebitMinor")
                .value(Number.class, sum -> assertThat(sum).hasToString("9223372036854875807"));
        expectSuspense(Long.MAX_VALUE, 100_000);
    }

    @Test
    void the_list_shows_the_oldest_hundred_and_the_rest_on_request() {
        IntStream.rangeClosed(1, 101).forEach(number -> asSuperuser("""
                        INSERT INTO payments.provider_event
                            (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id, received_at,
                             status, reason_code, finished_at)
                        VALUES (gen_random_uuid(), 'simpay', 'msg_%1$d', '', now(), 'v1,x', 'x', gen_random_uuid(),
                                now() - interval '%1$d minutes', 'QUARANTINED', 'UNREADABLE', now())""".formatted(number)));

        list().expectBody()
                .jsonPath("$.count")
                .isEqualTo(101)
                .jsonPath("$.unclear")
                .isEqualTo(101)
                .jsonPath("$.events.length()")
                .isEqualTo(100)
                .jsonPath("$.events[0].webhookId")
                .isEqualTo("msg_101")
                .jsonPath("$.events[99].webhookId")
                .isEqualTo("msg_2");
        list("&offset=100")
                .expectBody()
                .jsonPath("$.count")
                .isEqualTo(101)
                .jsonPath("$.events.length()")
                .isEqualTo(1)
                .jsonPath("$.events[0].webhookId")
                .isEqualTo("msg_1");
        list("&offset=-1").expectStatus().isBadRequest();
        list("&offset=x").expectStatus().isBadRequest();
    }

    @Test
    void an_empty_quarantine_is_shown_as_empty() {
        list().expectStatus()
                .isOk()
                .expectBody()
                .json(
                        "{\"count\": 0, \"capturesInSuspense\": [], \"capturesNotInLedger\": [], \"unclear\": 0, \"events\": []}",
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
        expectReleases(1);
        assertThat(database.sql(
                                "SELECT status || ' ' || attempts || ' of ' || attempt_limit FROM payments.provider_event")
                        .query(String.class)
                        .single())
                .isEqualTo("PROCESSED 11 of 20");
        assertThat(asSuperuser("""
                        SELECT operator, subject_id, reason FROM audit.operator_action
                        WHERE action = 'PROVIDER_EVENT_REQUEUED'"""))
                .singleElement(InstanceOfAssertFactories.map(String.class, Object.class))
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
        expectSuspense(100_000);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"reason\": null}",
                "{\"reason\": \"\"}",
                "{\"reason\": \"  \"}",
                "{\"reason\": \"\\u0000\"}",
                // Look empty, or show other text than is stored.
                "{\"reason\": \"\\u200b\"}",
                "{\"reason\": \"\\u00a0\"}",
                "{\"reason\": \"done\\u2028really\"}",
                "{\"reason\": \"done\\u202e\"}",
                "{\"reason\": \"...\"}"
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
    void two_requeues_at_once_count_as_one() throws SQLException {
        quarantineOne();
        var id = eventId();

        List<CompletableFuture<Integer>> answers;
        try (var blocker = TestDatabase.connect(Role.SUPERUSER)) { // only holds a lock
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("SELECT * FROM payments.provider_event FOR UPDATE");
            answers = Stream.of("first", "second")
                    .map(reason -> CompletableFuture.supplyAsync(() -> requeue(id, "{\"reason\": \"" + reason + "\"}")
                            .returnResult()
                            .getStatus()
                            .value()))
                    .toList();
            LockWaits.awaitBlockedSessions(2);
            blocker.rollback();
        }

        assertThat(answers.stream().map(CompletableFuture::join)).containsExactlyInAnyOrder(204, 409);
        assertThat(auditedRequeues()).isEqualTo(1);
    }

    @Test
    void a_requeue_and_its_audit_row_are_one_transaction() {
        quarantineOne();

        requeue(eventId(), "{\"reason\": \"try again\"}").expectStatus().isNoContent();

        assertThat(
                        asSuperuser(
                                "SELECT xmin::text FROM payments.provider_event UNION SELECT xmin::text FROM audit.operator_action"))
                .hasSize(1);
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
        for (var wait : new int[] {5, 10, 20, 40, 80, 160, 320, 600, 600}) {
            assertThat(worker.processNext()).isTrue();
            assertThat(database.sql(
                                    "SELECT extract(epoch FROM next_attempt_at - now())::int FROM payments.provider_event")
                            .query(Integer.class)
                            .single())
                    .as("seconds until the next attempt")
                    .isCloseTo(wait, within(2));
            makeEventsDue();
        }
        assertThat(worker.processNext()).as("the tenth attempt").isTrue();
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
        return (Long) asSuperuser(
                        "SELECT count(*) AS rows FROM audit.operator_action WHERE action = 'PROVIDER_EVENT_REQUEUED'")
                .getFirst()
                .get("rows");
    }

    /** Baht is in suspense. Other currencies are not in the books, and the list has to count them by itself. */
    private void expectTwiceFiftyThousand(String currency) {
        if (currency.equals("THB")) {
            expectInSuspense("100000");
            expectSuspense(50_000, 50_000);
        } else {
            expectNotInLedger("100000");
        }
    }

    private void expectNotInLedger(String amount) {
        expectTotal("capturesNotInLedger", amount);
    }

    private void expectInSuspense(String amount) {
        expectTotal("capturesInSuspense", amount);
    }

    private void expectTotal(String name, String amount) {
        list().expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$." + name + ".length()")
                .isEqualTo(1)
                .jsonPath("$." + name + "[0].amountMinor")
                .value(Number.class, sum -> assertThat(sum).hasToString(amount));
    }

    private ResponseSpec list() {
        return list("");
    }

    private ResponseSpec list(String more) {
        return http.get()
                .uri("/api/v1/provider-events?status=QUARANTINED" + more)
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
