package io.ledgerflow.payments;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Events that need a person. The money they report is not in the ledger, so its total is shown here. */
@Component
class Quarantine {

    private static final int LONGEST_LIST = 100;

    record Event(
            UUID id,
            String provider,
            String webhookId,
            String reasonCode,
            String lastError,
            String eventType,
            String providerPaymentId,
            Long reportedAmountMinor,
            String reportedCurrency,
            int attempts,
            Instant receivedAt) {}

    record Total(String currency, long amountMinor) {}

    /**
     * @param count all quarantined events, also those that are not in the list
     * @param reportedCaptures the captured money these events report. Events that say the same about the same payment are
     *     counted as one.
     * @param withoutReadableAmount events that may be about money, but whose amount could not be read
     * @param events the oldest ones, at most 100
     */
    record Overview(long count, List<Total> reportedCaptures, long withoutReadableAmount, List<Event> events) {}

    private final JdbcClient database;

    Quarantine(JdbcClient database) {
        this.database = database;
    }

    /** Several statements that must describe the same moment, hence one snapshot for all of them. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Overview overview() {
        var count = database.sql("SELECT count(*) FROM payments.provider_event WHERE status = 'QUARANTINED'")
                .query(Long.class)
                .single();
        var totals = database.sql("""
                        SELECT reported_currency AS currency, sum(reported_amount_minor) AS amount_minor
                        FROM (
                            SELECT DISTINCT provider, provider_payment_id, reported_currency, reported_amount_minor
                            FROM payments.provider_event
                            WHERE status = 'QUARANTINED' AND event_type = 'payment.captured'
                              AND reported_amount_minor IS NOT NULL AND reported_currency IS NOT NULL) AS captures
                        GROUP BY reported_currency
                        ORDER BY reported_currency""")
                .query((row, number) -> new Total(row.getString("currency"), row.getLong("amount_minor")))
                .list();
        var unreadable = database.sql("""
                        SELECT count(*) FROM payments.provider_event
                        WHERE status = 'QUARANTINED'
                          AND (event_type IS NULL
                              OR (event_type = 'payment.captured'
                                  AND (reported_amount_minor IS NULL OR reported_currency IS NULL)))""").query(Long.class).single();
        var events = database.sql("""
                        SELECT id, provider, webhook_id, reason_code, last_error, event_type, provider_payment_id,
                               reported_amount_minor, reported_currency, attempts, received_at
                        FROM payments.provider_event
                        WHERE status = 'QUARANTINED'
                        ORDER BY received_at, id
                        LIMIT ?""").param(LONGEST_LIST).query(Event.class).list();
        return new Overview(count, totals, unreadable, events);
    }
}
