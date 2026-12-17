package io.ledgerflow.payments;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Read from the database at each scrape, so the numbers are right after a restart and with several instances. */
@Component
class InboxMetrics {

    InboxMetrics(MeterRegistry metrics, JdbcClient database) {
        Gauge.builder("ledgerflow.inbox.oldest.waiting", database, InboxMetrics::oldestWaiting)
                .baseUnit("seconds")
                .description("Age of the oldest event that is not finished. Grows when the worker stands still.")
                .register(metrics);
        Gauge.builder("ledgerflow.inbox.quarantined", database, InboxMetrics::quarantined)
                .description("Events that need a person, because they could not be applied.")
                .register(metrics);
        Gauge.builder("ledgerflow.inbox.failed.after.capture", database, InboxMetrics::failedAfterCapture)
                .description("Payments reported as failed after they were captured. Ask the provider what that means.")
                .register(metrics);
    }

    private static double oldestWaiting(JdbcClient database) {
        return database.sql("""
                        SELECT coalesce(extract(epoch FROM now() - min(received_at)), 0)
                        FROM payments.provider_event WHERE status = 'RECEIVED'""").query(Double.class).single();
    }

    private static double failedAfterCapture(JdbcClient database) {
        return database.sql("SELECT count(*) FROM payments.provider_event WHERE reason_code = 'FAILED_AFTER_CAPTURE'")
                .query(Double.class)
                .single();
    }

    private static double quarantined(JdbcClient database) {
        return database.sql("SELECT count(*) FROM payments.provider_event WHERE status = 'QUARANTINED'")
                .query(Double.class)
                .single();
    }
}
