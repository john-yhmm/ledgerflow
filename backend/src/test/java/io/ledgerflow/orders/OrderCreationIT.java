package io.ledgerflow.orders;

import static io.ledgerflow.testing.Rejection.NOT_NULL_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.orders.OrderCreation.Item;
import io.ledgerflow.orders.OrderCreation.NewOrder;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;
import org.springframework.transaction.support.TransactionTemplate;

/** Alice sells tea at THB 300.00, Bob a teapot at THB 400.00. One order, one payment for all of it. */
class OrderCreationIT extends DatabaseTest {

    @Autowired
    OrderCreation creation;

    @Autowired
    TransactionTemplate transaction;

    UUID alice;
    UUID bob;

    @BeforeEach
    void twoSellers() {
        alice = seller("Alice");
        bob = seller("Bob");
    }

    @Test
    void an_order_with_items_from_several_sellers_has_one_payment_for_its_total() {
        var location = create(order("order-1", "pay_1"))
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.totalMinor")
                .isEqualTo(100_000)
                .jsonPath("$.items.length()")
                .isEqualTo(2)
                .returnResult()
                .getResponseHeaders()
                .getLocation();

        assertThat(asSuperuser("""
                        SELECT p.provider_payment_id, p.order_reference, p.amount_minor, p.status, o.total_minor
                        FROM orders.customer_order o JOIN payments.payment p ON p.id = o.payment_id"""))
                .singleElement()
                .satisfies(row ->
                        assertThat(row.values()).containsExactly("pay_1", "order-1", 100_000L, "PENDING", 100_000L));
        assertThat(location.getPath()).startsWith("/api/v1/orders/");
    }

    /** Order, items, payment and both audit rows exist together or not at all. */
    @Test
    void the_order_and_its_payment_are_one_transaction_and_both_are_audited() {
        create(order("order-1", "pay_1")).expectStatus().isCreated();

        assertThat(asSuperuser("""
                        SELECT xmin::text FROM orders.customer_order
                        UNION SELECT xmin::text FROM orders.order_item
                        UNION SELECT xmin::text FROM payments.payment
                        UNION SELECT xmin::text FROM audit.operator_action
                            WHERE action IN ('ORDER_CREATED', 'PAYMENT_REGISTERED')""")).hasSize(1);
        assertThat(asSuperuser("""
                        SELECT a.action || ' ' || (a.subject_id IN (o.id, o.payment_id)) AS action
                        FROM audit.operator_action a CROSS JOIN orders.customer_order o
                        WHERE a.action IN ('ORDER_CREATED', 'PAYMENT_REGISTERED') ORDER BY a.action"""))
                .extracting(row -> row.get("action"))
                .containsExactly("ORDER_CREATED true", "PAYMENT_REGISTERED true");
    }

    @Test
    void an_unknown_seller_stores_nothing() {
        var body = order("order-1", "pay_1")
                .replace(bob.toString(), UUID.randomUUID().toString());

        expectProblem(create(body), HttpStatus.CONFLICT, "SELLER_NOT_FOUND");

        expectNothingStored();
    }

    @Test
    void an_unknown_provider_stores_nothing() {
        expectProblem(
                create(order("order-1", "pay_1").replace("simpay", "nopay")),
                HttpStatus.BAD_REQUEST,
                "PROVIDER_UNKNOWN");

        expectNothingStored();
    }

    @Test
    void without_an_audit_row_there_is_neither_order_nor_payment() {
        var order = new NewOrder("order-1", "simpay", "pay_1", List.of(new Item(alice, "tea", 2, 30_000)));

        assertThat(Rejection.of(() -> creation.create(order, null)).sqlState()).isEqualTo(NOT_NULL_VIOLATION);

        expectNothingStored();
    }

    @Test
    void if_the_commit_fails_nothing_is_stored_and_the_order_can_be_created_again() throws SQLException {
        asOwner("""
                CREATE FUNCTION orders.fail_at_commit() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'simulated' USING ERRCODE = '40001'; END $$""");
        asOwner("""
                CREATE CONSTRAINT TRIGGER fail_at_commit AFTER INSERT ON orders.customer_order
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION orders.fail_at_commit()""");
        try {
            create(order("order-1", "pay_1")).expectStatus().is5xxServerError();

            expectNothingStored();
        } finally {
            asOwner("DROP FUNCTION orders.fail_at_commit() CASCADE");
        }

        create(order("order-1", "pay_1")).expectStatus().isCreated();
    }

    /**
     * The first request has inserted its order and not committed yet. The second waits at the unique key and learns
     * the outcome: if the first one commits, the reference or payment id is taken; if it rolls back, it is free.
     */
    @ParameterizedTest
    @CsvSource({
        "order-2, pay_1, true, PAYMENT_ALREADY_REGISTERED",
        "order-1, pay_2, true, ORDER_ALREADY_EXISTS",
        "order-1, pay_2, false, ",
        "order-2, pay_1, false, "
    })
    void of_two_orders_with_the_same_reference_or_payment_at_once_one_is_created(
            String reference, String paymentId, boolean firstCommits, String code) {
        var second = transaction.execute(status -> {
            creation.create(
                    new NewOrder("order-1", "simpay", "pay_1", List.of(new Item(alice, "tea", 4, 25_000))), "operator");
            var waiting = CompletableFuture.supplyAsync(() -> create(order(reference, paymentId)));
            LockWaits.awaitOneBlockedSession();
            if (!firstCommits) {
                status.setRollbackOnly();
            }
            return waiting;
        });

        var response = second.join();
        if (firstCommits) {
            expectProblem(response, HttpStatus.CONFLICT, code);
        } else {
            response.expectStatus().isCreated();
        }
        assertThat(asSuperuser("""
                        SELECT (SELECT count(*) FROM orders.customer_order) AS orders,
                               (SELECT count(*) FROM payments.payment) AS payments""").getFirst()).containsEntry("orders", 1L).containsEntry("payments", 1L);
    }

    @Test
    void an_order_can_have_a_hundred_items() {
        var items = String.join(", ", Collections.nCopies(100, """
                {"sellerId": "%s", "description": "tea", "quantity": 1, "unitPriceMinor": 1000}""".formatted(alice)));

        create(order("order-1", "pay_1").replaceAll("(?s)\\[.*]", Matcher.quoteReplacement("[" + items + "]")))
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.totalMinor")
                .isEqualTo(100_000);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"items\": []",
                "\"items\": null",
                "\"quantity\": 0",
                "\"quantity\": -1",
                "\"quantity\": 1.5",
                "\"quantity\": \"2\"",
                "\"quantity\": 2147483648",
                "\"unitPriceMinor\": 0",
                "\"unitPriceMinor\": 30000.5",
                "\"currency\": \"USD\"",
                "\"description\": \"\\u200b\"",
                "\"description\": null",
                "\"sellerId\": \"alice\"",
                "\"orderReference\": \"order 1\"",
                "\"providerPaymentId\": null",
                "\"discountMinor\": 100"
            })
    void unclear_or_impossible_input_stores_nothing(String change) {
        create(changed(change)).expectStatus().isBadRequest();

        expectNothingStored();
    }

    @Test
    void an_order_has_at_most_a_hundred_items() {
        var items = String.join(", ", Collections.nCopies(101, """
                {"sellerId": "%s", "description": "tea", "quantity": 1, "unitPriceMinor": 1000}""".formatted(alice)));

        create(order("order-1", "pay_1").replaceAll("(?s)\\[.*]", Matcher.quoteReplacement("[" + items + "]")))
                .expectStatus()
                .isBadRequest();

        expectNothingStored();
    }

    /** Each item fits into 64 bits, the order does not, or one item does not. */
    @ParameterizedTest
    @CsvSource({"1, 4611686018427387904", "2, 4611686018427387904"})
    void an_amount_beyond_64_bits_is_refused(int quantity, long price) {
        var body = order("order-1", "pay_1")
                .replace(
                        "\"quantity\": 2, \"unitPriceMinor\": 30000",
                        "\"quantity\": %d, \"unitPriceMinor\": %d".formatted(quantity, price))
                .replace(
                        "\"quantity\": 1, \"unitPriceMinor\": 40000",
                        "\"quantity\": 1, \"unitPriceMinor\": %d".formatted(price));

        expectProblem(create(body), HttpStatus.BAD_REQUEST, "AMOUNT_TOO_LARGE");

        expectNothingStored();
    }

    @Test
    void an_order_is_read_back_with_its_items_and_payment() {
        var location = create(order("order-1", "pay_1"))
                .expectStatus()
                .isCreated()
                .returnResult()
                .getResponseHeaders()
                .getLocation();

        http.get()
                .uri(location)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .json("""
                        {"orderReference": "order-1", "totalMinor": 100000, "currency": "THB",
                         "items": [{"lineNo": 1, "sellerId": "%s", "description": "jasmine tea", "quantity": 2,
                                    "unitPriceMinor": 30000, "amountMinor": 60000},
                                   {"lineNo": 2, "sellerId": "%s", "description": "teapot", "quantity": 1,
                                    "unitPriceMinor": 40000, "amountMinor": 40000}]}""".formatted(alice, bob))
                .jsonPath("$.paymentId")
                .isEqualTo(asSuperuser("SELECT id::text FROM payments.payment")
                        .getFirst()
                        .get("id"));
    }

    @Test
    void an_unknown_order_is_not_found() {
        expectProblem(
                http.get()
                        .uri("/api/v1/orders/{id}", UUID.randomUUID())
                        .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                        .exchange(),
                HttpStatus.NOT_FOUND,
                "ORDER_NOT_FOUND");
    }

    @Test
    void orders_are_refused_without_credentials() {
        http.post()
                .uri("/api/v1/orders")
                .contentType(MediaType.APPLICATION_JSON)
                .body(order("order-1", "pay_1"))
                .exchange()
                .expectStatus()
                .isUnauthorized();
        http.get()
                .uri("/api/v1/orders/{id}", UUID.randomUUID())
                .exchange()
                .expectStatus()
                .isUnauthorized();

        expectNothingStored();
    }

    /** The order of Alice and Bob with one field changed. */
    private String changed(String change) {
        var name = change.substring(0, change.indexOf(':'));
        var body = order("order-1", "pay_1");
        if (!body.contains(name)) {
            return body.replace("{\"orderReference\"", "{" + change + ", \"orderReference\"");
        }
        return body.replaceFirst(
                "(?s)" + Pattern.quote(name) + ": (\"[^\"]*\"|[^,}\\]]+|\\[.*])", Matcher.quoteReplacement(change));
    }

    /** 2 × 300.00 from Alice and 1 × 400.00 from Bob. */
    private String order(String reference, String paymentId) {
        return """
                {"orderReference": "%s", "provider": "simpay", "providerPaymentId": "%s", "currency": "THB",
                 "items": [{"sellerId": "%s", "description": "jasmine tea", "quantity": 2, "unitPriceMinor": 30000},
                           {"sellerId": "%s", "description": "teapot", "quantity": 1, "unitPriceMinor": 40000}]}""".formatted(reference, paymentId, alice, bob);
    }

    private void expectNothingStored() {
        assertThat(asSuperuser("""
                        SELECT (SELECT count(*) FROM orders.customer_order) + (SELECT count(*) FROM orders.order_item)
                               + (SELECT count(*) FROM payments.payment)
                               + (SELECT count(*) FROM audit.operator_action
                                  WHERE action IN ('ORDER_CREATED', 'PAYMENT_REGISTERED')) AS stored""").getFirst()).containsEntry("stored", 0L);
    }

    private ResponseSpec create(String body) {
        return http.post()
                .uri("/api/v1/orders")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange();
    }

    private static void expectProblem(ResponseSpec response, HttpStatus status, String code) {
        response.expectStatus()
                .isEqualTo(status)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo(code);
    }

    private UUID seller(String name) {
        var location = http.post()
                .uri("/api/v1/sellers")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"name\": \"%s\"}".formatted(name))
                .exchange()
                .expectStatus()
                .isCreated()
                .returnResult()
                .getResponseHeaders()
                .getLocation();
        return UUID.fromString(location.getPath().substring("/api/v1/sellers/".length()));
    }

    private static void asOwner(String statement) throws SQLException {
        try (var owner = TestDatabase.connect(Role.OWNER);
                var command = owner.createStatement()) {
            command.execute(statement);
        }
    }
}
