package io.ledgerflow;

import static io.ledgerflow.testing.SimpayWebhook.captured;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.MerchantServer;
import io.ledgerflow.testing.PackagedApplication;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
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

    @Test
    void waiting_and_given_up_work_is_measured() throws SQLException {
        assertThat(metric("ledgerflow_inbox_oldest_waiting_seconds")).isZero();
        assertThat(metric("ledgerflow_outbox_oldest_waiting_seconds")).isZero();
        assertThat(metric("ledgerflow_inbox_quarantined")).isZero();
        assertThat(metric("ledgerflow_outbox_dead")).isZero();

        storeEvent("RECEIVED", "NULL", "NULL");
        storeEvent("QUARANTINED", "'UNREADABLE'", "now()");
        storeOutboxEvent("PENDING", "NULL");
        storeOutboxEvent("DEAD", "now()");
        storeOutboxEvent("DEAD", "now()");

        assertThat(metric("ledgerflow_inbox_oldest_waiting_seconds")).isBetween(0.0, 10.0);
        assertThat(metric("ledgerflow_inbox_oldest_waiting_seconds")).isPositive();
        assertThat(metric("ledgerflow_outbox_oldest_waiting_seconds")).isPositive();
        assertThat(metric("ledgerflow_inbox_quarantined")).isEqualTo(1);
        assertThat(metric("ledgerflow_outbox_dead")).isEqualTo(2);
        database.sql("UPDATE messaging.outbox_event SET status = 'PENDING', finished_at = NULL")
                .update();
        assertThat(metric("ledgerflow_outbox_dead")).isZero();
        // These outbox events belong to no payment, which the final check would rightly refuse.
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
            var log = String.join("\n", application.log());
            assertThat(log)
                    .contains("Webhook rejected", "SIGNATURE_WRONG")
                    .doesNotContain(
                            OPERATOR_PASSWORD,
                            SimpayWebhook.CURRENT_SECRET.substring("whsec_".length()),
                            MerchantServer.SECRET.substring("whsec_".length()),
                            webhook.signature().substring("v1,".length()),
                            "amountMinor",
                            "100000");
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

    private void storeEvent(String status, String reason, String finished) {
        database.sql("""
                        INSERT INTO payments.provider_event
                            (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id)
                        VALUES (gen_random_uuid(), 'simpay', ?, '', now(), 'v1,x', 'x', gen_random_uuid())""").param("msg_" + status).update();
        database.sql(
                        "UPDATE payments.provider_event SET status = '%1$s', reason_code = %2$s, finished_at = %3$s WHERE webhook_id = 'msg_%1$s'"
                                .formatted(status, reason, finished))
                .update();
    }

    private void storeOutboxEvent(String status, String finished) {
        database.sql("""
                        INSERT INTO messaging.outbox_event (id, type, subject_id, payload, correlation_id)
                        VALUES (gen_random_uuid(), 'payment.captured', gen_random_uuid(), '{}', gen_random_uuid())""").update();
        database.sql("UPDATE messaging.outbox_event SET status = '%s', finished_at = %s WHERE attempts = 0"
                        .formatted(status, finished))
                .update();
        database.sql("UPDATE messaging.outbox_event SET attempts = 1").update();
    }
}
