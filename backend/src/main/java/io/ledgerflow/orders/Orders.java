package io.ledgerflow.orders;

import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Orders as they were created. They never change, so a read needs no lock and no snapshot across statements. */
@Component
class Orders {

    record OrderItem(
            int lineNo, UUID sellerId, String description, int quantity, long unitPriceMinor, long amountMinor) {}

    record Order(
            UUID id,
            String orderReference,
            UUID paymentId,
            long totalMinor,
            String currency,
            Instant createdAt,
            List<OrderItem> items) {}

    private final JdbcClient database;

    Orders(JdbcClient database) {
        this.database = database;
    }

    Optional<Order> find(UUID id) {
        return find("o.id = ?", id);
    }

    /** After a lost answer, the reference is what the operator still knows. */
    Optional<Order> findByReference(String orderReference) {
        return find("o.order_reference = ?", orderReference);
    }

    /** One statement, so order and items come from one moment. */
    private Optional<Order> find(String condition, Object value) {
        return database.sql("""
                        SELECT o.id, o.order_reference, o.payment_id, o.total_minor, o.currency, o.created_at,
                               i.line_no, i.seller_id, i.description, i.quantity, i.unit_price_minor, i.amount_minor
                        FROM orders.customer_order o JOIN orders.order_item i ON i.order_id = o.id
                        WHERE %s
                        ORDER BY i.line_no""".formatted(condition)).param(value).query((ResultSet rows) -> {
            Order order = null;
            var items = new ArrayList<OrderItem>();
            while (rows.next()) {
                if (order == null) {
                    order = new Order(
                            rows.getObject("id", UUID.class),
                            rows.getString("order_reference"),
                            rows.getObject("payment_id", UUID.class),
                            rows.getLong("total_minor"),
                            rows.getString("currency"),
                            rows.getObject("created_at", OffsetDateTime.class).toInstant(),
                            items);
                }
                items.add(new OrderItem(
                        rows.getInt("line_no"),
                        rows.getObject("seller_id", UUID.class),
                        rows.getString("description"),
                        rows.getInt("quantity"),
                        rows.getLong("unit_price_minor"),
                        rows.getLong("amount_minor")));
            }
            return Optional.ofNullable(order);
        });
    }
}
