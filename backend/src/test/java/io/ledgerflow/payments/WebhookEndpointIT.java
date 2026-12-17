package io.ledgerflow.payments;

import static io.ledgerflow.testing.Rejection.INSUFFICIENT_PRIVILEGE;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import io.ledgerflow.shared.WebhookSecret;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.Socket;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;

class WebhookEndpointIT extends DatabaseTest {

    private static final int LIMIT = 65_536;

    @Autowired
    JdbcClient database;

    @LocalServerPort
    int port;

    @Test
    void a_valid_webhook_is_stored_byte_for_byte_and_acknowledged() {
        // Line breaks, spacing, key order and a non-ASCII character must survive.
        var webhook = SimpayWebhook.of("msg_1", "{ \"b\" : 1,\r\n\t\"a\":\"ฝ\" }");

        send(webhook).expectStatus().isOk();

        var event =
                database.sql("SELECT * FROM payments.provider_event").query().singleRow();
        assertThat(event.get("body")).isEqualTo(webhook.body());
        assertThat(event)
                .containsEntry("provider", "simpay")
                .containsEntry("webhook_id", "msg_1")
                .containsEntry("signature", webhook.signature())
                .containsEntry(
                        "key_id",
                        WebhookSecret.parse(SimpayWebhook.CURRENT_SECRET).keyId())
                .containsEntry("status", "RECEIVED")
                .containsEntry("attempts", 0);
        assertThat(event.get("correlation_id")).isInstanceOf(UUID.class);
    }

    @Test
    void during_a_rotation_the_older_secret_still_works_and_is_recorded() {
        var webhook = SimpayWebhook.signed(
                "msg_1", now(), SimpayWebhook.authorized("pay_1").getBytes(UTF_8), SimpayWebhook.PREVIOUS_SECRET);

        send(webhook).expectStatus().isOk();

        assertThat(database.sql("SELECT key_id FROM payments.provider_event")
                        .query(String.class)
                        .single())
                .isEqualTo(WebhookSecret.parse(SimpayWebhook.PREVIOUS_SECRET).keyId());
    }

    /** What is not JSON is stored as well: a 200 promises only that the bytes are safe. */
    @Test
    void the_content_is_not_judged_here() {
        send(SimpayWebhook.of("msg_1", "this is not JSON")).expectStatus().isOk();

        assertThat(storedEvents()).isEqualTo(1);
    }

    @Test
    void a_repeated_webhook_is_acknowledged_but_stored_once() {
        var body = SimpayWebhook.captured("pay_1", 100_000).getBytes(UTF_8);

        send(SimpayWebhook.signed("msg_1", now() - 60, body, SimpayWebhook.CURRENT_SECRET))
                .expectStatus()
                .isOk();
        // A repeated attempt has a new timestamp and therefore a new signature.
        send(SimpayWebhook.signed("msg_1", now(), body, SimpayWebhook.CURRENT_SECRET))
                .expectStatus()
                .isOk();

        assertThat(storedEvents()).isEqualTo(1);
    }

    @Test
    void the_same_webhook_twice_at_the_same_moment_is_stored_once() throws Exception {
        var webhook = SimpayWebhook.of("msg_1", SimpayWebhook.captured("pay_1", 100_000));

        CompletableFuture<ResponseSpec> first;
        CompletableFuture<ResponseSpec> second;
        try (var blocker = TestDatabase.connect(Role.SUPERUSER)) {
            blocker.setAutoCommit(false);
            try (var insert = blocker.prepareStatement("""
                    INSERT INTO payments.provider_event
                        (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id)
                    VALUES (gen_random_uuid(), 'simpay', 'msg_1', ?, now(), 'v1,x', 'x', gen_random_uuid())""")) {
                insert.setBytes(1, webhook.body());
                insert.executeUpdate();
            }
            // Both requests now wait for the same uncommitted row. Undoing it releases them together.
            first = CompletableFuture.supplyAsync(() -> send(webhook));
            second = CompletableFuture.supplyAsync(() -> send(webhook));
            LockWaits.awaitBlockedSessions(2);
            blocker.rollback();
        }

        first.join().expectStatus().isOk();
        second.join().expectStatus().isOk();
        assertThat(storedEvents()).isEqualTo(1);
    }

    @Test
    void the_same_id_with_another_body_is_kept_as_well() {
        send(SimpayWebhook.of("msg_1", SimpayWebhook.captured("pay_1", 100_000)))
                .expectStatus()
                .isOk();
        send(SimpayWebhook.of("msg_1", SimpayWebhook.captured("pay_1", 999)))
                .expectStatus()
                .isOk();

        assertThat(storedEvents()).isEqualTo(2);
    }

    @Test
    void a_forged_webhook_is_refused_and_leaves_no_trace() {
        var genuine = SimpayWebhook.of("msg_1", SimpayWebhook.captured("pay_1", 100_000));
        var forged = new SimpayWebhook(
                genuine.id(),
                genuine.timestamp(),
                SimpayWebhook.captured("pay_1", 900_000).getBytes(UTF_8),
                genuine.signature());

        send(forged)
                .expectStatus()
                .isUnauthorized()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("WEBHOOK_REJECTED");

        assertThat(storedEvents()).isZero();
    }

    @Test
    void the_answer_does_not_say_why_a_webhook_was_refused() {
        var stale = SimpayWebhook.signed("msg_1", now() - 3_600, "{}".getBytes(UTF_8), SimpayWebhook.CURRENT_SECRET);
        var unsigned = new SimpayWebhook("msg_1", now(), "{}".getBytes(UTF_8), "v1,AAAA");

        var answers = Stream.of(send("simpay", stale), send("simpay", unsigned), send("nobody", unsigned))
                .map(response -> new String(response.expectStatus()
                                .isUnauthorized()
                                .expectBody()
                                .returnResult()
                                .getResponseBodyContent())
                        .replaceAll("/webhooks/[a-z]+", ""))
                .distinct();

        assertThat(answers).hasSize(1);
        assertThat(storedEvents()).isZero();
    }

    @Test
    void the_operator_password_does_not_open_the_webhook_endpoint() {
        http.post()
                .uri("/webhooks/simpay")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(APPLICATION_JSON)
                .body("{}")
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    @Test
    void only_post_to_a_provider_path_exists() {
        http.get().uri("/webhooks/simpay").exchange().expectStatus().isForbidden();
        http.post().uri("/webhooks/simpay/extra").exchange().expectStatus().isForbidden();
    }

    @Test
    void the_largest_allowed_body_is_stored() {
        send(SimpayWebhook.of("msg_1", "x".repeat(LIMIT))).expectStatus().isOk();

        assertThat(storedEvents()).isEqualTo(1);
    }

    @Test
    void a_larger_body_is_refused_even_with_a_valid_signature() {
        send(SimpayWebhook.of("msg_1", "x".repeat(LIMIT + 1)))
                .expectStatus()
                .isEqualTo(HttpStatus.CONTENT_TOO_LARGE)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("WEBHOOK_TOO_LARGE");

        assertThat(storedEvents()).isZero();
    }

    /** A sender without a signature must not be able to fill our memory. */
    @Test
    void a_huge_body_is_refused_without_reading_it() throws Exception {
        try (var connection = new Socket(InetAddress.getLoopbackAddress(), port)) {
            connection.setSoTimeout(5_000);
            var request = connection.getOutputStream();
            request.write("""
                    POST /webhooks/simpay HTTP/1.1\r
                    Host: localhost\r
                    Content-Type: application/json\r
                    Content-Length: 1000000000\r
                    \r
                    """.getBytes(US_ASCII));
            request.write(new byte[LIMIT + 1]);
            request.flush();

            // The other 999,934,463 announced bytes never come, so only a reader that stops early can answer.
            var answer = new BufferedReader(new InputStreamReader(connection.getInputStream(), US_ASCII)).readLine();
            assertThat(answer).startsWith("HTTP/1.1 413");
        }
    }

    /** Spring would otherwise write an upload to disk before the content type is looked at. */
    @Test
    void an_upload_is_refused_for_its_type_and_not_read() {
        var upload = "--b\r\nContent-Disposition: form-data; name=\"f\"; filename=\"f\"\r\n\r\n%s\r\n--b--\r\n"
                .formatted("x".repeat(2_000_000));

        // With uploads switched on, the answer is 413, which shows that the body was read and stored first.
        send("simpay", SimpayWebhook.of("msg_1", upload), MediaType.parseMediaType("multipart/form-data; boundary=b"))
                .expectStatus()
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void only_json_is_accepted() {
        send("simpay", SimpayWebhook.of("msg_1", "a=b"), APPLICATION_FORM_URLENCODED)
                .expectStatus()
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void when_the_database_does_not_answer_the_webhook_is_not_acknowledged() throws Exception {
        try (var blocker = TestDatabase.connect(Role.SUPERUSER)) {
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("LOCK TABLE payments.provider_event IN ACCESS EXCLUSIVE MODE");

            send(SimpayWebhook.of("msg_1", "{}"))
                    .expectStatus()
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo("TEMPORARILY_UNAVAILABLE");
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE payments.provider_event SET body = ''",
                "UPDATE payments.provider_event SET signature = ''",
                "UPDATE payments.provider_event SET received_at = now()",
                "DELETE FROM payments.provider_event"
            })
    void stored_evidence_cannot_be_changed_by_the_application(String statement) {
        assertThat(Rejection.of(() -> database.sql(statement).update()).sqlState())
                .isEqualTo(INSUFFICIENT_PRIVILEGE);
    }

    private ResponseSpec send(SimpayWebhook webhook) {
        return send("simpay", webhook);
    }

    private ResponseSpec send(String provider, SimpayWebhook webhook) {
        return send(provider, webhook, APPLICATION_JSON);
    }

    private ResponseSpec send(String provider, SimpayWebhook webhook, MediaType type) {
        return http.post()
                .uri("/webhooks/" + provider)
                .contentType(type)
                .header("webhook-id", webhook.id())
                .header("webhook-timestamp", Long.toString(webhook.timestamp()))
                .header("webhook-signature", webhook.signature())
                .body(webhook.body())
                .exchange();
    }

    private long storedEvents() {
        return database.sql("SELECT count(*) FROM payments.provider_event")
                .query(Long.class)
                .single();
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }
}
