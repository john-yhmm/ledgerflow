package io.ledgerflow;

import static io.ledgerflow.testing.SimpayWebhook.captured;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.MerchantServer;
import io.ledgerflow.testing.PackagedApplication;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ObservabilityIT extends DatabaseTest {

    @Autowired
    JdbcClient database;

    @Autowired
    JsonMapper json;

    @Test
    void webhooks_are_counted_by_result() {
        var stored = metric("ledgerflow_webhooks_total{result=\"stored\"}");
        var repeated = metric("ledgerflow_webhooks_total{result=\"repeated\"}");
        var rejected = metric("ledgerflow_webhooks_total{result=\"rejected_signature_wrong\"}");

        deliver("msg_1", "{}");
        deliver("msg_1", "{}");
        http.post()
                .uri("/webhooks/simpay")
                .contentType(MediaType.APPLICATION_JSON)
                .header("webhook-id", "msg_2")
                .header("webhook-timestamp", Long.toString(Instant.now().getEpochSecond()))
                .header("webhook-signature", "v1,AAAA")
                .body("{}")
                .exchange()
                .expectStatus()
                .isUnauthorized();

        assertThat(metric("ledgerflow_webhooks_total{result=\"stored\"}") - stored)
                .isEqualTo(1);
        assertThat(metric("ledgerflow_webhooks_total{result=\"repeated\"}") - repeated)
                .isEqualTo(1);
        assertThat(metric("ledgerflow_webhooks_total{result=\"rejected_signature_wrong\"}") - rejected)
                .isEqualTo(1);
    }

    /** Asked in a new process, because in this one other tests may have produced some of them already. */
    @Test
    void every_result_is_known_from_the_start() throws Exception {
        try (var application = PackagedApplication.start("counters").awaitHealthy()) {
            var metrics = get(application, "/actuator/prometheus");

            for (var result : List.of(
                    "stored",
                    "repeated",
                    "not_stored",
                    "rejected_too_large",
                    "rejected_provider_unknown",
                    "rejected_headers_malformed",
                    "rejected_timestamp_outside_tolerance",
                    "rejected_signature_wrong")) {
                assertThat(metrics).contains("ledgerflow_webhooks_total{result=\"" + result + "\"} 0.0");
            }
        }
    }

    @Test
    void the_age_is_that_of_the_oldest_row_that_is_still_waiting() throws SQLException {
        assertThat(metric("ledgerflow_inbox_oldest_waiting_seconds")).isZero();
        assertThat(metric("ledgerflow_outbox_oldest_waiting_seconds")).isZero();

        storeEvent("new", "1 second", "RECEIVED", null);
        storeEvent("old", "1 hour", "RECEIVED", null);
        storeEvent("finished long ago", "1 day", "PROCESSED", null);
        storeOutboxEvent("1 second", "PENDING");
        storeOutboxEvent("2 hours", "PENDING");
        storeOutboxEvent("1 day", "PUBLISHED");

        assertThat(metric("ledgerflow_inbox_oldest_waiting_seconds")).isCloseTo(3_600, within(60.0));
        assertThat(metric("ledgerflow_outbox_oldest_waiting_seconds")).isCloseTo(7_200, within(60.0));
        // These outbox events belong to no payment, which the final check would rightly refuse.
        TestDatabase.emptyTables();
    }

    @Test
    void rows_that_need_a_person_are_counted() throws SQLException {
        storeEvent("1", "1 hour", "QUARANTINED", "UNREADABLE");
        storeEvent("2", "1 hour", "IGNORED", "FAILED_AFTER_CAPTURE");
        storeEvent("3", "1 hour", "IGNORED", "FAILED_AFTER_CAPTURE");
        storeEvent("4", "1 hour", "IGNORED", "NOTHING_NEW");
        storeOutboxEvent("1 hour", "DEAD");
        storeOutboxEvent("1 hour", "DEAD");
        storeOutboxEvent("1 hour", "DEAD");
        storeOutboxEvent("1 hour", "PENDING");

        assertThat(metric("ledgerflow_inbox_quarantined")).isEqualTo(1);
        assertThat(metric("ledgerflow_inbox_failed_after_capture")).isEqualTo(2);
        assertThat(metric("ledgerflow_outbox_dead")).isEqualTo(3);
        TestDatabase.emptyTables();
    }

    /** The whole way of one payment through the packaged application, followed only by its logs. */
    @Test
    void one_correlation_id_links_the_logs_and_they_contain_nothing_secret() throws Exception {
        MerchantServer.instance().reset();
        registerPayment("pay_1", 100_000);
        var webhook = SimpayWebhook.of("msg_1", captured("pay_1", 100_000));

        try (var application = PackagedApplication.start("observability").awaitHealthy()) {
            assertThat(send(application, webhook)).isEqualTo(200);
            assertThat(send(application, new SimpayWebhook("msg_2", webhook.timestamp(), webhook.body(), "v1,AAAA")))
                    .isEqualTo(401);
            await("the notification")
                    .atMost(Duration.ofSeconds(30))
                    .until(() -> database.sql("SELECT count(*) FROM messaging.outbox_event WHERE status = 'PUBLISHED'")
                                    .query(Long.class)
                                    .single()
                            == 1);
            expectCaptures(100_000);

            var correlationId = database.sql("SELECT correlation_id::text FROM payments.provider_event")
                    .query(String.class)
                    .single();
            await("the last log line")
                    .atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(application.log().stream()
                                    .map(this::parse)
                                    .filter(line -> correlationId.equals(
                                            line.path("correlationId").stringValue(null)))
                                    .map(line -> line.path("message").stringValue()))
                            .containsExactly("Webhook stored", "Event processed", "Notification delivered"));
            assertThat(String.join("\n", application.log())).contains("Webhook rejected", "SIGNATURE_WRONG");
            assertContainsNothingSecret(application, webhook);
        }
    }

    /** Failures log the most, and exceptions bring their own texts with them. */
    @Test
    void failures_do_not_write_amounts_or_secrets_to_the_log() throws Exception {
        MerchantServer.instance().reset();
        registerPayment("pay_1", 100_000);
        var wrongAmount = SimpayWebhook.of("msg_1", captured("pay_1", 100_000).replace("100000", "100000.99"));
        var payment = registerPayment("pay_2", 100_000);
        // An entry that nobody should have posted. The unique key then rejects the real one.
        asSuperuser("""
                WITH entry AS (
                    INSERT INTO ledger.journal_entry (id, posting_type, source_id, currency, total_minor, effective_at,
                                                      accounting_date, correlation_id)
                    VALUES (gen_random_uuid(), 'PAYMENT_CAPTURE', '%s', 'THB', 100000, '2026-12-01T10:00+07',
                            '2026-12-01', gen_random_uuid())
                    RETURNING id, source_id)
                INSERT INTO ledger.journal_line (entry_id, line_no, account_code, side, amount_minor, payment_id)
                SELECT id, 1, '1100', 'D', 100000, source_id FROM entry
                UNION ALL SELECT id, 2, '2100', 'C', 100000, source_id FROM entry""".formatted(payment));

        try (var application = PackagedApplication.start("failures").awaitHealthy()) {
            assertThat(send(application, wrongAmount)).isEqualTo(200);
            assertThat(send(application, SimpayWebhook.of("msg_2", captured("pay_2", 100_000))))
                    .isEqualTo(200);
            await("both events in quarantine")
                    .atMost(Duration.ofSeconds(30))
                    .until(() ->
                            database.sql("SELECT count(*) FROM payments.provider_event WHERE status = 'QUARANTINED'")
                                            .query(Long.class)
                                            .single()
                                    == 2);
            await("the log")
                    .atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(String.join("\n", application.log()))
                            .contains("AMOUNT_INVALID", "DATABASE_REJECTED", "journal_entry_one_per_fact"));
            assertContainsNothingSecret(application, wrongAmount);
            // PostgreSQL's own detail: "Key (posting_type, source_id)=(PAYMENT_CAPTURE, ...) already exists."
            assertThat(String.join("\n", application.log())).doesNotContain("Key (", "already exists");
        }
        TestDatabase.emptyTables();
    }

    private static void assertContainsNothingSecret(PackagedApplication application, SimpayWebhook webhook)
            throws IOException {
        assertThat(String.join("\n", application.log()))
                .doesNotContain(
                        OPERATOR_PASSWORD,
                        Role.APP.password(),
                        SimpayWebhook.CURRENT_SECRET.substring("whsec_".length()),
                        MerchantServer.SECRET.substring("whsec_".length()),
                        webhook.signature().substring("v1,".length()),
                        "amountMinor",
                        "100000");
    }

    private static String get(PackagedApplication application, String path) throws Exception {
        var credentials = Base64.getEncoder().encodeToString(("operator:" + OPERATOR_PASSWORD).getBytes(UTF_8));
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(application.uri(path))
                    .header("Authorization", "Basic " + credentials)
                    .build();
            return client.send(request, BodyHandlers.ofString()).body();
        }
    }

    /** Every line of the packaged application must be JSON, otherwise a log collector drops or splits it. */
    private JsonNode parse(String line) {
        return json.readTree(line);
    }

    private static int send(PackagedApplication application, SimpayWebhook webhook) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(application.uri("/webhooks/simpay"))
                    .header("Content-Type", "application/json")
                    .header("webhook-id", webhook.id())
                    .header("webhook-timestamp", Long.toString(webhook.timestamp()))
                    .header("webhook-signature", webhook.signature())
                    .POST(BodyPublishers.ofByteArray(webhook.body()))
                    .build();
            return client.send(request, BodyHandlers.discarding()).statusCode();
        }
    }

    private double metric(String name) {
        var metrics = new String(
                http.get()
                        .uri("/actuator/prometheus")
                        .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                        .exchange()
                        .expectStatus()
                        .isOk()
                        .expectBody()
                        .returnResult()
                        .getResponseBodyContent(),
                UTF_8);
        return metrics.lines()
                .filter(line -> line.startsWith(name + " "))
                .mapToDouble(line -> Double.parseDouble(line.substring(name.length() + 1)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no metric " + name));
    }

    private static void storeEvent(String id, String age, String status, String reason) {
        asSuperuser("""
                INSERT INTO payments.provider_event
                    (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id, received_at, status,
                     reason_code, finished_at)
                VALUES (gen_random_uuid(), 'simpay', 'msg_%s', '', now(), 'v1,x', 'x', gen_random_uuid(),
                        now() - interval '%s', '%s', %s, %s)""".formatted(
                        id,
                        age,
                        status,
                        reason == null ? "NULL" : "'" + reason + "'",
                        status.equals("RECEIVED") ? "NULL" : "now()"));
    }

    private static void storeOutboxEvent(String age, String status) {
        asSuperuser("""
                INSERT INTO messaging.outbox_event
                    (id, type, subject_id, payload, correlation_id, created_at, status, finished_at)
                VALUES (gen_random_uuid(), 'payment.captured', gen_random_uuid(), '{}', gen_random_uuid(),
                        now() - interval '%s', '%s', %s)""".formatted(age, status, status.equals("PENDING") ? "NULL" : "now()"));
    }
}
