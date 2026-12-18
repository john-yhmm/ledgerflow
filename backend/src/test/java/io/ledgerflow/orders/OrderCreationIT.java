package io.ledgerflow.orders;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.orders.OrderCreation.Item;
import io.ledgerflow.orders.OrderCreation.NewOrder;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Alice sells tea at THB 300.00, Bob a teapot at THB 400.00. One order, one payment for all of it. */
class OrderCreationIT extends DatabaseTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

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
                        SELECT a.action || ' ' || a.operator || ' '
                                   || (a.subject_id = CASE a.action WHEN 'ORDER_CREATED' THEN o.id ELSE o.payment_id END)
                               AS action
                        FROM audit.operator_action a CROSS JOIN orders.customer_order o
                        WHERE a.action IN ('ORDER_CREATED', 'PAYMENT_REGISTERED') ORDER BY a.action"""))
                .extracting(row -> row.get("action"))
                .containsExactly("ORDER_CREATED operator true", "PAYMENT_REGISTERED operator true");
    }

    @Test
    void an_unknown_seller_stores_nothing() {
        var body = order("order-1", "pay_1")
                .replace(bob.toString(), UUID.randomUUID().toString());

        expectProblem(create(body), HttpStatus.CONFLICT, "ORDER_SELLER_NOT_FOUND");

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

    /** The order's own audit row fails, after the payment and its audit row were written. */
    @Test
    void without_an_audit_row_there_is_neither_order_nor_payment() throws SQLException {
        // The application role cannot create triggers. The owner makes only this one audit row fail.
        asOwner("""
                CREATE FUNCTION audit.refuse_order_created() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'simulated' USING ERRCODE = 'check_violation', CONSTRAINT = 'simulated'; END $$""");
        asOwner("""
                CREATE TRIGGER refuse_order_created BEFORE INSERT ON audit.operator_action
                    FOR EACH ROW WHEN (NEW.action = 'ORDER_CREATED') EXECUTE FUNCTION audit.refuse_order_created()""");
        try {
            var order = new NewOrder("order-1", "simpay", "pay_1", List.of(new Item(alice, "tea", 2, 30_000)));

            assertThat(Rejection.of(() -> creation.create(order, "operator")))
                    .isEqualTo(new Rejection(CHECK_VIOLATION, "simulated"));

            expectNothingStored();
        } finally {
            asOwner("DROP FUNCTION audit.refuse_order_created() CASCADE");
        }
    }

    @Test
    void if_the_commit_fails_nothing_is_stored_and_the_order_can_be_created_again() throws SQLException {
        // The application role cannot create triggers. The owner makes the commit fail.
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
        create(withItems(100))
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.totalMinor")
                .isEqualTo(100_000);
    }

    /**
     * One field of the order of Alice and Bob changed. A refusal by validation names the field; a value that cannot be
     * read at all, or an unknown field, is refused before validation and names none.
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "/items                   | []           | items",
                "/items                   | null         | items",
                "/items/0/quantity        | 0            | items[0].quantity",
                "/items/0/quantity        | -1           | items[0].quantity",
                "/items/0/quantity        | 1.5          |",
                "/items/0/quantity        | '\"2\"'       |",
                "/items/0/quantity        | 2147483648   |",
                "/items/0/unitPriceMinor  | 0            | items[0].unitPriceMinor",
                "/items/0/unitPriceMinor  | 30000.5      |",
                "/currency                | '\"USD\"'     | currency",
                "/items/0/description     | '\"\\u200b\"'  | items[0].description",
                "/items/0/description     | null         | items[0].description",
                "/items/0/description     | '\"tea\\u202e\"' | items[0].description",
                "/items/0/sellerId        | '\"alice\"'   |",
                "/orderReference          | '\"order 1\"' | orderReference",
                "/providerPaymentId       | null         | providerPaymentId",
                "/discountMinor           | 100          |"
            })
    void unclear_or_impossible_input_stores_nothing(String field, String value, String refused) {
        var response =
                create(changed(field, value)).expectStatus().isBadRequest().expectBody();

        if (refused == null) {
            response.jsonPath("$.errors").doesNotExist();
        } else {
            response.jsonPath("$.errors[*].field").isEqualTo(List.of(refused));
        }
        expectNothingStored();
    }

    /** Proves that a changed body is still a valid order when the change is valid. */
    @Test
    void a_changed_order_that_is_still_valid_is_created() {
        create(changed("/items/0/quantity", "3"))
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.totalMinor")
                .isEqualTo(130_000);
    }

    @Test
    void an_order_has_at_most_a_hundred_items() {
        create(withItems(101))
                .expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.errors[*].field")
                .isEqualTo(List.of("items"));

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

    /** Two orders, so that reading the wrong one, or any one, is noticed. */
    @Test
    void an_order_is_read_back_with_its_items_and_payment() {
        create(order("order-1", "pay_1")).expectStatus().isCreated();
        var location = create(order("order-2", "pay_2"))
                .expectStatus()
                .isCreated()
                .returnResult()
                .getResponseHeaders()
                .getLocation();
        var id = location.getPath().substring("/api/v1/orders/".length());

        for (var uri : List.of(location.getPath(), "/api/v1/orders?orderReference=order-2")) {
            http.get()
                    .uri(uri)
                    .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .json("""
                            {"orderReference": "order-2", "totalMinor": 100000, "currency": "THB",
                             "items": [{"lineNo": 1, "sellerId": "%s", "description": "jasmine tea", "quantity": 2,
                                        "unitPriceMinor": 30000, "amountMinor": 60000},
                                       {"lineNo": 2, "sellerId": "%s", "description": "teapot", "quantity": 1,
                                        "unitPriceMinor": 40000, "amountMinor": 40000}]}""".formatted(alice, bob))
                    .jsonPath("$.id")
                    .isEqualTo(id)
                    .jsonPath("$.items[*].lineNo")
                    .isEqualTo(List.of(1, 2))
                    .jsonPath("$.paymentId")
                    .isEqualTo(asSuperuser("SELECT id::text FROM payments.payment WHERE provider_payment_id = 'pay_2'")
                            .getFirst()
                            .get("id"));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"/api/v1/orders/00000000-0000-0000-0000-000000000000", "/api/v1/orders?orderReference=order-9"})
    void an_unknown_order_is_not_found(String uri) {
        create(order("order-1", "pay_1")).expectStatus().isCreated();

        expectProblem(
                http.get()
                        .uri(uri)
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
        http.get()
                .uri("/api/v1/orders?orderReference=order-1")
                .exchange()
                .expectStatus()
                .isUnauthorized();

        expectNothingStored();
    }

    /** The order of Alice and Bob with the value at one JSON pointer replaced, or added if it is not there. */
    private String changed(String pointer, String value) {
        var order = (ObjectNode) JSON.readTree(order("order-1", "pay_1"));
        var parent = order.at(pointer.substring(0, pointer.lastIndexOf('/')));
        var name = pointer.substring(pointer.lastIndexOf('/') + 1);
        var replacement = JSON.readTree(value);
        if (parent instanceof ArrayNode array) {
            array.set(Integer.parseInt(name), replacement);
        } else {
            ((ObjectNode) parent).set(name, replacement);
        }
        return JSON.writeValueAsString(order);
    }

    /** The order of Alice and Bob with this many items of THB 10.00 from Alice. */
    private String withItems(int count) {
        var order = (ObjectNode) JSON.readTree(order("order-1", "pay_1"));
        var items = order.putArray("items");
        for (var line = 0; line < count; line++) {
            items.addObject()
                    .put("sellerId", alice.toString())
                    .put("description", "tea")
                    .put("quantity", 1)
                    .put("unitPriceMinor", 1_000);
        }
        return JSON.writeValueAsString(order);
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
