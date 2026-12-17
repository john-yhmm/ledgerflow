package io.ledgerflow.messaging;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Read from the database at each scrape, so the numbers are right after a restart and with several instances. */
@Component
class OutboxMetrics {

    OutboxMetrics(MeterRegistry metrics, JdbcClient database, OutboxQueue queue) {
        Gauge.builder("ledgerflow.outbox.oldest.waiting", database, OutboxMetrics::oldestWaiting)
                .baseUnit("seconds")
                .description("Age of the oldest undelivered notification. Grows when the merchant does not answer.")
                .register(metrics);
        Gauge.builder("ledgerflow.outbox.dead", queue, OutboxQueue::countDead)
                .description("Notifications that were given up. The merchant does not know about these payments.")
                .register(metrics);
    }

    private static double oldestWaiting(JdbcClient database) {
        return database.sql("""
                        SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)
                        FROM messaging.outbox_event WHERE status = 'PENDING'""").query(Double.class).single();
    }
}
