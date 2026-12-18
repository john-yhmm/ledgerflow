package io.ledgerflow.messaging;

import static io.ledgerflow.testing.Rejection.UNIQUE_VIOLATION;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import io.ledgerflow.shared.Money;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.MerchantServer;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

class OutboxRelayIT extends DatabaseTest {

    private static final UUID PAYMENT = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final String PAYLOAD = """
            {"type":"payment.captured","timestamp":"2026-12-01T03:00:00Z","data":{\
            "paymentId":"00000000-0000-0000-0000-00000000000a","orderReference":"order-1",\
            "amountMinor":100000,"currency":"THB","paymentVersion":1}}""";

    private final MerchantServer merchant = MerchantServer.instance();

    @Autowired
    Outbox outbox;

    @Autowired
    OutboxQueue queue;

    @Autowired
    OutboxRelay relay;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    JdbcClient database;

    @BeforeEach
    void announceOneCapture() {
        merchant.reset();
        transaction.executeWithoutResult(status -> outbox.announce(new CapturedPayment(
                PAYMENT, "order-1", Money.thb(100_000), Instant.parse("2026-12-01T03:00:00Z"), 1, UUID.randomUUID())));
    }

    /** The event here belongs to no payment, so it must not reach the check that compares the two. */
    @AfterEach
    void removeTheEvent() throws SQLException {
        TestDatabase.emptyTables();
    }

    @Test
    void the_merchant_receives_a_signed_notification() {
        assertThat(relay.publishNext()).isTrue();

        assertThat(merchant.received()).singleElement().satisfies(notification -> {
            assertThat(new String(notification.body(), UTF_8)).isEqualTo(PAYLOAD);
            assertThat(notification.id()).isEqualTo(event().get("id").toString());
            assertThat(notification.timestamp()).isCloseTo(Instant.now().getEpochSecond(), within(5L));
            // Calculated by the test's own code.
            assertThat(notification)
                    .usingRecursiveComparison()
                    .isEqualTo(SimpayWebhook.signed(
                            notification.id(),
                            notification.timestamp(),
                            PAYLOAD.getBytes(UTF_8),
                            MerchantServer.SECRET));
        });
        assertThat(event()).containsEntry("status", "PUBLISHED").containsEntry("attempts", 1);
        assertThat(relay.publishNext()).as("nothing is left").isFalse();
    }

    @Test
    void no_transaction_is_open_while_the_merchant_is_called() {
        var open = new AtomicLong(-1);
        merchant.behave(exchange -> {
            open.set(openTransactions());
            exchange.sendResponseHeaders(204, -1);
        });

        relay.publishNext();

        assertThat(open).hasValue(0);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("failures")
    void without_a_clear_yes_the_same_notification_is_sent_again(
            String description, MerchantServer.Behaviour failure, String error) {
        merchant.behave(failure);
        relay.publishNext();

        assertThat(event())
                .containsEntry("status", "PENDING")
                .containsEntry("attempts", 1)
                .containsEntry("last_error", error);
        assertThat(relay.publishNext()).as("not before the wait is over").isFalse();

        merchant.behave(MerchantServer.status(200));
        makeEventsDue();
        relay.publishNext();

        assertThat(event()).containsEntry("status", "PUBLISHED").containsEntry("attempts", 2);
        assertThat(merchant.received()).hasSize(2).allSatisfy(notification -> {
            assertThat(notification.id()).isEqualTo(event().get("id").toString());
            assertThat(new String(notification.body(), UTF_8)).isEqualTo(PAYLOAD);
        });
    }

    static Stream<Arguments> failures() {
        return Stream.of(
                Arguments.of("server error", MerchantServer.status(500), "HTTP_500"),
                Arguments.of("not found", MerchantServer.status(404), "HTTP_404"),
                Arguments.of(
                        "redirect, which is not followed",
                        (MerchantServer.Behaviour) exchange -> {
                            exchange.getResponseHeaders()
                                    .add("Location", MerchantServer.instance().url());
                            exchange.sendResponseHeaders(307, -1);
                        },
                        "HTTP_307"),
                Arguments.of(
                        "no answer in time",
                        (MerchantServer.Behaviour) exchange -> pause(Duration.ofSeconds(2)),
                        "TIMEOUT"),
                // The merchant has processed it, but we cannot know that. This is why delivery is "at least once".
                Arguments.of(
                        "connection lost before the answer",
                        (MerchantServer.Behaviour) exchange -> exchange.close(),
                        "NO_ANSWER"));
    }

    @Test
    void an_endless_answer_does_not_hold_the_relay() {
        var stop = new CountDownLatch(1);
        merchant.behave(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            while (stop.getCount() > 0) {
                exchange.getResponseBody().write(new byte[1024]);
                exchange.getResponseBody().flush();
            }
        });

        try {
            // Preemptively, because without the protection this call would never come back.
            assertTimeoutPreemptively(Duration.ofSeconds(5), relay::publishNext);
        } finally {
            stop.countDown();
        }

        assertThat(event()).containsEntry("status", "PUBLISHED");
    }

    @Test
    void the_waits_between_attempts_grow_up_to_one_hour() {
        merchant.behave(MerchantServer.status(500));

        for (var seconds : new int[] {5, 10, 20, 40, 80, 160, 320, 640, 1_280, 2_560, 3_600, 3_600, 3_600, 3_600}) {
            relay.publishNext();
            assertThat(database.sql("""
                                    SELECT extract(epoch FROM next_attempt_at - now())::int
                                    FROM messaging.outbox_event""").query(Integer.class).single()).isCloseTo(seconds, within(2));
            makeEventsDue();
        }
    }

    @Test
    void after_fifteen_attempts_the_event_is_dead_visible_and_can_be_requeued() {
        useUpAllAttempts();
        assertThat(event())
                .containsEntry("status", "DEAD")
                .containsEntry("attempts", 15)
                .containsEntry("last_error", "HTTP_500");
        listDead()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.count")
                .isEqualTo(1)
                .jsonPath("$.events[0].id")
                .isEqualTo(event().get("id").toString())
                .jsonPath("$.events[0].subjectId")
                .isEqualTo(PAYMENT.toString())
                .jsonPath("$.events[0].lastError")
                .isEqualTo("HTTP_500");

        merchant.reset();
        requeue("{\"reason\": \"merchant is back\"}").expectStatus().isNoContent();
        assertThat(event()).containsEntry("attempts", 15).containsEntry("attempt_limit", 30);
        assertThat(
                        asSuperuser(
                                "SELECT xmin::text FROM messaging.outbox_event UNION SELECT xmin::text FROM audit.operator_action"))
                .as("requeue and audit row in one transaction")
                .hasSize(1);
        relay.publishNext();

        assertThat(event()).containsEntry("status", "PUBLISHED").containsEntry("attempts", 16);
        assertThat(merchant.received()).hasSize(1);
        assertThat(asSuperuser("SELECT action, subject_id, operator, reason FROM audit.operator_action"))
                .singleElement(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("action", "OUTBOX_EVENT_REQUEUED")
                .containsEntry("subject_id", event().get("id"))
                .containsEntry("operator", "operator")
                .containsEntry("reason", "merchant is back");
        listDead().expectBody().jsonPath("$.count").isEqualTo(0);
    }

    @Test
    void an_event_that_kills_every_relay_ends_as_dead() {
        for (var attempt = 1; attempt <= 15; attempt++) {
            assertThat(queue.claimNext()).isPresent();
            makeEventsDue();
        }

        relay.publishNext();

        assertThat(event()).containsEntry("status", "DEAD");
        assertThat(merchant.received()).isEmpty();
    }

    @Test
    void a_late_failure_cannot_touch_a_newer_claim_but_a_late_success_counts() {
        var old = queue.claimNext().orElseThrow();
        makeEventsDue();
        var current = queue.claimNext().orElseThrow();
        var before = event();

        assertThat(queue.recordFailure(old, "LATE")).isFalse();
        assertThat(event()).isEqualTo(before);

        // Whichever attempt it was: the merchant has the notification.
        queue.markPublished(old);
        assertThat(event()).containsEntry("status", "PUBLISHED");
        assertThat(queue.recordFailure(current, "LATE")).isFalse();
        assertThat(event()).containsEntry("status", "PUBLISHED");
    }

    /** It was slow, another instance gave up in the meantime, and then the merchant said yes after all. */
    @Test
    void a_success_is_recorded_even_after_the_event_was_given_up() {
        var slow = queue.claimNext().orElseThrow();
        queue.giveUp(slow, "TIMEOUT");
        assertThat(event()).containsEntry("status", "DEAD");

        queue.markPublished(slow);

        assertThat(event()).containsEntry("status", "PUBLISHED");
    }

    @Test
    void the_list_of_dead_events_continues_after_the_first_hundred() {
        for (var number = 1; number <= 101; number++) {
            asSuperuser("""
                    INSERT INTO messaging.outbox_event
                        (id, type, subject_id, payload, correlation_id, created_at, status, finished_at, last_error)
                    VALUES (gen_random_uuid(), 'payment.captured', gen_random_uuid(), '{}', gen_random_uuid(),
                            now() - interval '%1$d minutes', 'DEAD', now(), 'number %1$d')""".formatted(number));
        }

        listDead()
                .expectBody()
                .jsonPath("$.count")
                .isEqualTo(101)
                .jsonPath("$.events.length()")
                .isEqualTo(100)
                .jsonPath("$.events[0].lastError")
                .isEqualTo("number 101");
        listDead("&offset=100")
                .expectBody()
                .jsonPath("$.events.length()")
                .isEqualTo(1)
                .jsonPath("$.events[0].lastError")
                .isEqualTo("number 1");
    }

    @Test
    void two_requeues_at_once_count_as_one() throws SQLException {
        useUpAllAttempts();

        List<CompletableFuture<Integer>> answers;
        try (var blocker = TestDatabase.connect(Role.SUPERUSER)) { // only holds a lock
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("SELECT * FROM messaging.outbox_event FOR UPDATE");
            answers = Stream.of("first", "second")
                    .map(reason -> CompletableFuture.supplyAsync(() -> requeue("{\"reason\": \"" + reason + "\"}")
                            .returnResult()
                            .getStatus()
                            .value()))
                    .toList();
            LockWaits.awaitBlockedSessions(2);
            blocker.rollback();
        }

        assertThat(answers.stream().map(CompletableFuture::join)).containsExactlyInAnyOrder(204, 409);
        assertThat(asSuperuser("SELECT * FROM audit.operator_action")).hasSize(1);
    }

    @Test
    void the_claim_lasts_longer_than_the_slowest_allowed_call() {
        queue.claimNext();

        assertThat(database.sql("SELECT extract(epoch FROM next_attempt_at - now())::int FROM messaging.outbox_event")
                        .query(Integer.class)
                        .single())
                .isCloseTo(90, within(2));
    }

    @Test
    void a_payment_is_announced_once() {
        assertThat(Rejection.of(() -> transaction.executeWithoutResult(status -> outbox.announce(new CapturedPayment(
                        PAYMENT, "order-1", Money.thb(100_000), Instant.now(), 1, UUID.randomUUID())))))
                .isEqualTo(new Rejection(UNIQUE_VIOLATION, "outbox_event_one_per_subject"));
    }

    @Test
    void the_claim_is_committed_before_the_merchant_is_called() {
        var attempts = new AtomicLong();
        merchant.behave(exchange -> {
            attempts.set(((Number) event().get("attempts")).longValue());
            exchange.sendResponseHeaders(204, -1);
        });

        relay.publishNext();

        assertThat(attempts).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"reason\": \" \"}",
                "{\"reason\": \"a\\nb\"}",
                "{\"reason\": \"\\u200b\"}",
                "{\"reason\": \"a\\u0085b\"}"
            })
    void a_requeue_needs_a_reason(String body) {
        useUpAllAttempts();

        requeue(body).expectStatus().isBadRequest();

        assertThat(event()).containsEntry("status", "DEAD");
    }

    @Test
    void only_dead_events_can_be_requeued() {
        requeue("{\"reason\": \"x\"}").expectStatus().isEqualTo(HttpStatus.CONFLICT);
        http.post()
                .uri("/api/v1/outbox-events/" + UUID.randomUUID() + "/requeue")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(APPLICATION_JSON)
                .body("{\"reason\": \"x\"}")
                .exchange()
                .expectStatus()
                .isNotFound();

        assertThat(asSuperuser("SELECT * FROM audit.operator_action")).isEmpty();
    }

    @Test
    void both_endpoints_are_refused_without_credentials() {
        http.get()
                .uri("/api/v1/outbox-events?status=DEAD")
                .exchange()
                .expectStatus()
                .isUnauthorized();
        http.post()
                .uri("/api/v1/outbox-events/" + UUID.randomUUID() + "/requeue")
                .contentType(APPLICATION_JSON)
                .body("{\"reason\": \"x\"}")
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    @Test
    void an_announcement_without_a_transaction_is_refused() {
        assertThatExceptionOfType(IllegalTransactionStateException.class)
                .isThrownBy(() -> outbox.announce(new CapturedPayment(
                        UUID.randomUUID(), "order-1", Money.thb(1), Instant.now(), 1, UUID.randomUUID())));
    }

    private void useUpAllAttempts() {
        merchant.behave(MerchantServer.status(500));
        for (var attempt = 1; attempt <= 15; attempt++) {
            assertThat(relay.publishNext()).isTrue();
            makeEventsDue();
        }
        assertThat(relay.publishNext()).isFalse();
    }

    private void makeEventsDue() {
        database.sql("UPDATE messaging.outbox_event SET next_attempt_at = now()")
                .update();
    }

    private Map<String, Object> event() {
        return database.sql("""
                        SELECT id, status, attempts, attempt_limit, last_error, next_attempt_at, finished_at
                        FROM messaging.outbox_event""").query().singleRow();
    }

    private ResponseSpec listDead() {
        return listDead("");
    }

    private ResponseSpec listDead(String more) {
        return http.get()
                .uri("/api/v1/outbox-events?status=DEAD" + more)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange();
    }

    private ResponseSpec requeue(String body) {
        return http.post()
                .uri("/api/v1/outbox-events/" + event().get("id") + "/requeue")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(APPLICATION_JSON)
                .body(body)
                .exchange();
    }

    private static long openTransactions() throws IOException {
        try (var superuser = TestDatabase.connect(Role.SUPERUSER);
                var rows = superuser.createStatement().executeQuery("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE usename = 'ledgerflow_app' AND xact_start IS NOT NULL""")) {
            rows.next();
            return rows.getLong(1);
        } catch (SQLException e) {
            throw new IOException(e);
        }
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
