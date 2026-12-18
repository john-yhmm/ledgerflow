package io.ledgerflow.orders;

import io.ledgerflow.audit.AuditLog;
import io.ledgerflow.audit.OperatorAction;
import io.ledgerflow.payments.ExpectedPayments;
import io.ledgerflow.payments.ExpectedPayments.ExpectedPayment;
import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Creates an order and the one payment that pays for all of it. */
@Service
class OrderCreation {

    record Item(UUID sellerId, String description, int quantity, long unitPriceMinor) {}

    record NewOrder(String orderReference, String provider, String providerPaymentId, List<Item> items) {}

    record CreatedItem(
            int lineNo, UUID sellerId, String description, int quantity, long unitPriceMinor, long amountMinor) {}

    record CreatedOrder(
            UUID id,
            String orderReference,
            UUID paymentId,
            long totalMinor,
            String currency,
            Instant createdAt,
            List<CreatedItem> items) {}

    private final JdbcClient database;
    private final ExpectedPayments payments;
    private final AuditLog audit;

    OrderCreation(JdbcClient database, ExpectedPayments payments, AuditLog audit) {
        this.database = database;
        this.payments = payments;
        this.audit = audit;
    }

    /**
     * Order, items, payment and both audit rows are one transaction. There is no check for an existing order or payment
     * first: two requests could both pass it. The unique keys decide.
     */
    @Transactional
    CreatedOrder create(NewOrder order, String operator) {
        var items = priced(order.items());
        var total = total(items);
        if (!allSellersExist(order.items())) {
            throw OrderProblem.sellerInOrderNotFound();
        }
        var paymentId = payments.expect(
                new ExpectedPayment(
                        order.provider(), order.providerPaymentId(), order.orderReference(), Money.thb(total)),
                operator);
        var id = UUID.randomUUID();
        // A repeated reference inserts nothing, and the exception below undoes the payment as well.
        var createdAt = database.sql("""
                        INSERT INTO orders.customer_order (id, order_reference, payment_id, total_minor, currency)
                        VALUES (?, ?, ?, ?, 'THB')
                        ON CONFLICT ON CONSTRAINT customer_order_one_per_reference DO NOTHING
                        RETURNING created_at""")
                .params(id, order.orderReference(), paymentId, total)
                .query(OffsetDateTime.class)
                .optional()
                .orElseThrow(OrderProblem::alreadyExists)
                .toInstant();
        for (var item : items) {
            database.sql("""
                            INSERT INTO orders.order_item
                                (order_id, line_no, seller_id, description, quantity, unit_price_minor, amount_minor)
                            VALUES (?, ?, ?, ?, ?, ?, ?)""")
                    .params(
                            id,
                            item.lineNo(),
                            item.sellerId(),
                            item.description(),
                            item.quantity(),
                            item.unitPriceMinor(),
                            item.amountMinor())
                    .update();
        }
        audit.record(operator, OperatorAction.ORDER_CREATED, id, null);
        return new CreatedOrder(id, order.orderReference(), paymentId, total, "THB", createdAt, items);
    }

    /** Exact arithmetic: an amount beyond 64 bits is refused, never wrapped around. */
    private static List<CreatedItem> priced(List<Item> items) {
        var priced = new ArrayList<CreatedItem>();
        for (var item : items) {
            try {
                priced.add(new CreatedItem(
                        priced.size() + 1,
                        item.sellerId(),
                        item.description(),
                        item.quantity(),
                        item.unitPriceMinor(),
                        Math.multiplyExact(item.quantity(), item.unitPriceMinor())));
            } catch (ArithmeticException e) {
                throw OrderProblem.amountTooLarge();
            }
        }
        return priced;
    }

    private static long total(List<CreatedItem> items) {
        try {
            return items.stream().mapToLong(CreatedItem::amountMinor).reduce(0, Math::addExact);
        } catch (ArithmeticException e) {
            throw OrderProblem.amountTooLarge();
        }
    }

    /** Sellers are never deleted, so a seller that exists now still exists at the commit. */
    private boolean allSellersExist(List<Item> items) {
        var wanted = new HashSet<UUID>();
        items.forEach(item -> wanted.add(item.sellerId()));
        var found = database.sql("SELECT count(*) FROM orders.seller WHERE id = ANY (?)")
                .param(wanted.toArray(UUID[]::new))
                .query(Long.class)
                .single();
        return found == wanted.size();
    }
}
