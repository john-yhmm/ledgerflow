package io.ledgerflow.orders;

import io.ledgerflow.audit.AuditLog;
import io.ledgerflow.audit.OperatorAction;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Businesses that sell through the marketplace. They have a name and nothing else yet: no login, no commission. */
@Component
class Sellers {

    record Seller(UUID id, String name, Instant createdAt) {}

    private final JdbcClient database;
    private final AuditLog audit;

    Sellers(JdbcClient database, AuditLog audit) {
        this.database = database;
        this.audit = audit;
    }

    /** The seller and its audit row are one transaction. */
    @Transactional
    Seller register(String name, String operator) {
        var id = UUID.randomUUID();
        var seller = database.sql("INSERT INTO orders.seller (id, name) VALUES (?, ?) RETURNING id, name, created_at")
                .params(id, name)
                .query((row, number) -> seller(
                        row.getObject("id", UUID.class),
                        row.getString("name"),
                        row.getObject("created_at", OffsetDateTime.class)))
                .single();
        audit.record(operator, OperatorAction.SELLER_REGISTERED, id, null);
        return seller;
    }

    Optional<Seller> find(UUID id) {
        return database.sql("SELECT id, name, created_at FROM orders.seller WHERE id = ?")
                .param(id)
                .query((row, number) -> seller(
                        row.getObject("id", UUID.class),
                        row.getString("name"),
                        row.getObject("created_at", OffsetDateTime.class)))
                .optional();
    }

    private static Seller seller(UUID id, String name, OffsetDateTime createdAt) {
        return new Seller(id, name, createdAt.toInstant());
    }
}
