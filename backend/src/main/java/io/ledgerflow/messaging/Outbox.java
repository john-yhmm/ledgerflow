package io.ledgerflow.messaging;

import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Accepts news for the merchant as part of the caller's transaction. Sending happens later. */
@Component
public class Outbox {

    private static final String PAYMENT_CAPTURED = "payment.captured";

    record Payload(String type, Instant timestamp, Data data) {

        record Data(UUID paymentId, String orderReference, long amountMinor, String currency, long paymentVersion) {}
    }

    private final JdbcClient database;
    private final JsonMapper json;

    Outbox(JdbcClient database, JsonMapper json) {
        this.database = database;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void announce(CapturedPayment payment) {
        var payload = new Payload(
                PAYMENT_CAPTURED,
                payment.capturedAt(),
                new Payload.Data(
                        payment.paymentId(),
                        payment.orderReference(),
                        payment.amount().minorUnits(),
                        payment.amount().currency().getCurrencyCode(),
                        payment.paymentVersion()));
        database.sql("""
                        INSERT INTO messaging.outbox_event (id, type, subject_id, payload, correlation_id)
                        VALUES (?, ?, ?, ?, ?)""")
                .params(
                        UUID.randomUUID(),
                        PAYMENT_CAPTURED,
                        payment.paymentId(),
                        json.writeValueAsString(payload),
                        payment.correlationId())
                .update();
    }
}
