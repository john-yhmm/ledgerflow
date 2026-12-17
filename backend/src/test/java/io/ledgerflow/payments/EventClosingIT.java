package io.ledgerflow.payments;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static io.ledgerflow.testing.Rejection.NOT_NULL_VIOLATION;
import static io.ledgerflow.testing.Rejection.RESTRICT_VIOLATION;
import static io.ledgerflow.testing.SimpayWebhook.captured;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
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

        assertThat(Rejection.of(() -> closing.close(eventId("msg_1"), null, "no operator", null))
                        .sqlState())
                .isEqualTo(NOT_NULL_VIOLATION);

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
}
