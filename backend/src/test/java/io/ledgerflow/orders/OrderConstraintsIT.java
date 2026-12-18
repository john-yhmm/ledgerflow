package io.ledgerflow.orders;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static io.ledgerflow.testing.Rejection.FOREIGN_KEY_VIOLATION;
import static io.ledgerflow.testing.Rejection.INSUFFICIENT_PRIVILEGE;
import static io.ledgerflow.testing.Rejection.RESTRICT_VIOLATION;
import static io.ledgerflow.testing.Rejection.UNIQUE_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What PostgreSQL itself accepts as an order, whoever writes it. Written as the application role, and every statement
 * here is followed by a real commit: the important checks run only then.
 */
class OrderConstraintsIT extends DatabaseTest {

    private static final Rejection DOES_NOT_ADD_UP = new Rejection(CHECK_VIOLATION, "customer_order_adds_up");
    private static final Rejection OTHER_PAYMENT = new Rejection(CHECK_VIOLATION, "customer_order_matches_payment");

    @FunctionalInterface
    interface Work {
        void on(Connection app) throws SQLException;
    }

    private UUID payment;
    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();

    /** THB 1,000.00: 2 × 300.00 from Alice and 1 × 400.00 from Bob. */
    @BeforeEach
    void aPaymentAndTwoSellers() throws SQLException {
        payment = registerPayment("pay_1", 100_000);
        commit(app -> {
            run(
                    app,
                    "INSERT INTO orders.seller (id, name) VALUES ('%s', 'Alice'), ('%s', 'Bob')".formatted(alice, bob));
        });
    }

    @Test
    void an_order_whose_items_add_up_to_its_payment_is_accepted() throws SQLException {
        var order = UUID.randomUUID();
        commit(app -> {
            order(app, order, 100_000);
            item(app, order, 1, alice, 2, 30_000);
            item(app, order, 2, bob, 1, 40_000);
        });

        assertThat(asSuperuser("SELECT count(*) AS items FROM orders.order_item")
                        .getFirst())
                .containsEntry("items", 2L);
    }

    /**
     * The sum alone could hide an item that takes money away: 3 × 400.00 and −1 × 200.00 also make 1,000.00, and LF-014
     * would pay the seller a negative amount.
     */
    @ParameterizedTest
    @CsvSource({
        "1, 3, 40000, 2, -1, 20000, order_item_quantity_positive",
        "1, 2, 50000, 2, 1, 0, order_item_unit_price_positive",
        "1, 1, 100000, 101, 1, 0, order_item_line_no_range"
    })
    void each_item_is_checked_on_its_own(
            int line, int quantity, long price, int otherLine, int otherQuantity, long otherPrice, String constraint) {
        var order = UUID.randomUUID();

        assertThat(Rejection.of(() -> commit(app -> {
                    order(app, order, 100_000);
                    item(app, order, line, alice, quantity, price);
                    item(app, order, otherLine, bob, otherQuantity, otherPrice);
                })))
                .isEqualTo(new Rejection(CHECK_VIOLATION, constraint));
    }

    /** The payment of an order is new: registered for this reference, and not reported on by the provider yet. */
    @ParameterizedTest
    @CsvSource({
        "order_reference = 'order-9', customer_order_matches_payment",
        "status = 'AUTHORIZED', customer_order_payment_is_new"
    })
    void an_order_cannot_take_over_another_payment(String change, String constraint) {
        asSuperuser("UPDATE payments.payment SET " + change);
        var order = UUID.randomUUID();

        assertThat(Rejection.of(() -> commit(app -> {
                    order(app, order, 100_000, "order-pay_1");
                    item(app, order, 1, alice, 2, 50_000);
                })))
                .isEqualTo(new Rejection(CHECK_VIOLATION, constraint));
    }

    /** Not even the owner changes an order, as with the ledger. */
    @ParameterizedTest
    @CsvSource({
        "UPDATE orders.customer_order SET created_at = now(), customer_order_never_changes",
        "DELETE FROM orders.order_item, order_item_never_changes",
        "TRUNCATE orders.order_item, order_item_never_truncated",
        "TRUNCATE orders.customer_order CASCADE, customer_order_never_truncated"
    })
    void the_owner_cannot_change_an_order_either(String change, String constraint) throws SQLException {
        var order = UUID.randomUUID();
        commit(app -> {
            order(app, order, 100_000);
            item(app, order, 1, alice, 2, 50_000);
        });

        assertThat(Rejection.of(() -> {
                    try (var owner = TestDatabase.connect(Role.OWNER)) {
                        run(owner, change);
                    }
                }))
                .isEqualTo(new Rejection(RESTRICT_VIOLATION, constraint));
    }

    @ParameterizedTest
    @ValueSource(longs = {90_000, 110_000})
    void items_that_do_not_add_up_to_the_total_are_refused(long total) {
        var order = UUID.randomUUID();

        assertThat(Rejection.of(() -> commit(app -> {
                    order(app, order, total);
                    item(app, order, 1, alice, 2, 30_000);
                    item(app, order, 2, bob, 1, 40_000);
                })))
                .isEqualTo(DOES_NOT_ADD_UP);
    }

    @Test
    void an_order_without_items_is_refused() {
        assertThat(Rejection.of(() -> commit(app -> order(app, UUID.randomUUID(), 100_000))))
                .isEqualTo(DOES_NOT_ADD_UP);
    }

    /** The items add up, but to another amount than the payment expects. */
    @Test
    void an_order_that_does_not_match_its_payment_is_refused() {
        var order = UUID.randomUUID();

        assertThat(Rejection.of(() -> commit(app -> {
                    order(app, order, 90_000);
                    item(app, order, 1, alice, 3, 30_000);
                })))
                .isEqualTo(OTHER_PAYMENT);
    }

    @Test
    void an_item_must_cost_its_quantity_times_its_price() {
        var order = UUID.randomUUID();

        assertThat(Rejection.of(() -> commit(app -> {
                    order(app, order, 100_000);
                    run(app, """
                            INSERT INTO orders.order_item
                                (order_id, line_no, seller_id, description, quantity, unit_price_minor, amount_minor)
                            VALUES ('%s', 1, '%s', 'tea', 2, 30000, 100000)""".formatted(order, alice));
                })))
                .isEqualTo(new Rejection(CHECK_VIOLATION, "order_item_amount_is_quantity_times_price"));
    }

    /** A quantity times a price beyond 64 bits is refused by the check, not by an overflow somewhere else. */
    @Test
    void an_item_beyond_64_bits_is_refused_by_its_own_check() {
        var order = UUID.randomUUID();

        assertThat(Rejection.of(() -> commit(app -> {
                    order(app, order, 100_000);
                    run(app, """
                            INSERT INTO orders.order_item
                                (order_id, line_no, seller_id, description, quantity, unit_price_minor, amount_minor)
                            VALUES ('%s', 1, '%s', 'tea', 2, 9223372036854775807, 100000)""".formatted(order, alice));
                })))
                .isEqualTo(new Rejection(CHECK_VIOLATION, "order_item_amount_is_quantity_times_price"));
    }

    /** Running the check early and adding an item afterwards does not get around it. */
    @Test
    void an_item_added_after_an_early_check_is_checked_again() {
        var order = UUID.randomUUID();

        assertThat(Rejection.of(() -> commit(app -> {
                    order(app, order, 100_000);
                    item(app, order, 1, alice, 2, 30_000);
                    item(app, order, 2, bob, 1, 40_000);
                    run(app, "SET CONSTRAINTS ALL IMMEDIATE");
                    run(app, "SET CONSTRAINTS ALL DEFERRED");
                    item(app, order, 3, bob, 1, 1);
                })))
                .isEqualTo(DOES_NOT_ADD_UP);
    }

    @Test
    void an_item_cannot_be_added_to_an_order_later() throws SQLException {
        var order = UUID.randomUUID();
        commit(app -> {
            order(app, order, 100_000);
            item(app, order, 1, alice, 2, 30_000);
            item(app, order, 2, bob, 1, 40_000);
        });

        assertThat(Rejection.of(() -> commit(app -> item(app, order, 3, bob, 1, 1))))
                .isEqualTo(DOES_NOT_ADD_UP);
    }

    @Test
    void a_payment_belongs_to_one_order_only() throws SQLException {
        var first = UUID.randomUUID();
        commit(app -> {
            order(app, first, 100_000, "order-pay_1");
            item(app, first, 1, alice, 2, 50_000);
        });
        var second = UUID.randomUUID();

        assertThat(Rejection.of(() -> commit(app -> {
                    order(app, second, 100_000, "order-2");
                    item(app, second, 1, alice, 2, 50_000);
                })))
                .isEqualTo(new Rejection(UNIQUE_VIOLATION, "customer_order_one_per_payment"));
    }

    @Test
    void an_order_reference_is_used_once() throws SQLException {
        var first = UUID.randomUUID();
        commit(app -> {
            order(app, first, 100_000, "order-pay_1");
            item(app, first, 1, alice, 2, 50_000);
        });
        var other = registerPayment("pay_2", 100_000);

        assertThat(Rejection.of(() -> commit(app -> run(app, """
                        INSERT INTO orders.customer_order (id, order_reference, payment_id, total_minor, currency)
                        VALUES (gen_random_uuid(), 'order-pay_1', '%s', 100000, 'THB')""".formatted(other)))))
                .isEqualTo(new Rejection(UNIQUE_VIOLATION, "customer_order_one_per_reference"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"payment", "seller"})
    void an_order_names_a_payment_and_sellers_that_exist(String missing) {
        var order = UUID.randomUUID();
        if (missing.equals("payment")) {
            payment = UUID.randomUUID();
        }

        assertThat(Rejection.of(() -> commit(app -> {
                    order(app, order, 100_000);
                    item(app, order, 1, missing.equals("seller") ? UUID.randomUUID() : alice, 2, 50_000);
                })))
                .isEqualTo(new Rejection(
                        FOREIGN_KEY_VIOLATION,
                        missing.equals("payment") ? "customer_order_payment_exists" : "order_item_seller_exists"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE orders.seller SET name = 'Mallory'",
                "DELETE FROM orders.seller",
                "UPDATE orders.customer_order SET total_minor = 1",
                "DELETE FROM orders.customer_order",
                "UPDATE orders.order_item SET quantity = 1",
                "DELETE FROM orders.order_item",
                "TRUNCATE orders.order_item"
            })
    void the_application_cannot_change_or_delete_anything(String change) throws SQLException {
        var order = UUID.randomUUID();
        commit(app -> {
            order(app, order, 100_000);
            item(app, order, 1, alice, 2, 50_000);
        });

        assertThat(Rejection.of(() -> commit(app -> run(app, change))).sqlState())
                .isEqualTo(INSUFFICIENT_PRIVILEGE);
    }

    /** registerPayment names the order "order-" and the provider payment id, and an order must use the same. */
    private void order(Connection app, UUID order, long total) throws SQLException {
        order(app, order, total, "order-pay_1");
    }

    private void order(Connection app, UUID order, long total, String reference) throws SQLException {
        run(app, """
                INSERT INTO orders.customer_order (id, order_reference, payment_id, total_minor, currency)
                VALUES ('%s', '%s', '%s', %d, 'THB')""".formatted(order, reference, payment, total));
    }

    private static void item(Connection app, UUID order, int line, UUID seller, int quantity, long price)
            throws SQLException {
        run(app, """
                INSERT INTO orders.order_item
                    (order_id, line_no, seller_id, description, quantity, unit_price_minor, amount_minor)
                VALUES ('%s', %d, '%s', 'item %d', %d, %d, %d)""".formatted(order, line, seller, line, quantity, price, quantity * price));
    }

    private static void run(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void commit(Work work) throws SQLException {
        try (var app = TestDatabase.connect(Role.APP)) {
            app.setAutoCommit(false);
            work.on(app);
            app.commit();
        }
    }
}
