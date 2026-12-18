package io.ledgerflow.audit;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class AuditLog {

    private final JdbcClient database;

    AuditLog(JdbcClient database) {
        this.database = database;
    }

    /**
     * Joins the caller's transaction, so the action and its record exist together or not at all.
     *
     * @param reason may be null only when something is registered or created: a payment, a seller, an order. The database
     *     checks it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(String operator, OperatorAction action, UUID subject, String reason) {
        database.sql("INSERT INTO audit.operator_action (operator, action, subject_id, reason) VALUES (?, ?, ?, ?)")
                .params(operator, action.name(), subject, reason)
                .update();
    }
}
