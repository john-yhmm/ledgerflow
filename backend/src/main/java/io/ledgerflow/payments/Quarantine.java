package io.ledgerflow.payments;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Events that need a person, and the captured money among them that the ledger does not know about. */
@Component
class Quarantine {

    private static final int LONGEST_LIST = 100;

    /** @param paymentStatus the state of the payment the event is about; null if there is no such payment */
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
            Instant occurredAt,
            String paymentStatus,
            int attempts,
            Instant receivedAt) {}

    /** The sum of many 64-bit amounts can be larger than 64 bits, and this view must never fail because of a number. */
    record Total(String currency, BigInteger amountMinor) {}

    /**
     * @param count all quarantined events, also those that are not in the list
     * @param capturesNotInLedger money the provider says it captured and that we have not posted. Events that say the
     *     same are counted once, and captures that were posted after all are left out.
     * @param unclear events that may also be about money but are not in that sum: unreadable ones, types we do not
     *     support, and captures without a readable amount
     * @param events at most 100, the oldest first
     */
    record Overview(long count, List<Total> capturesNotInLedger, long unclear, List<Event> events) {}

    private final JdbcClient database;

    Quarantine(JdbcClient database) {
        this.database = database;
    }

    /** Several statements that must describe the same moment, hence one snapshot for all of them. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Overview overview(int offset) {
        var count = database.sql("SELECT count(*) FROM payments.provider_event WHERE status = 'QUARANTINED'")
                .query(Long.class)
                .single();
        // An unreadable payment id is NULL, and DISTINCT takes two NULLs for the same payment. Hence the event id.
        // A second capture is extra money, although its payment is in the ledger with the same amount.
        var totals = database.sql("""
                        SELECT reported_currency AS currency, sum(reported_amount_minor) AS amount_minor
                        FROM (
                            SELECT DISTINCT e.provider, coalesce(e.provider_payment_id, e.id::text), e.occurred_at,
                                   e.reported_currency, e.reported_amount_minor
                            FROM payments.provider_event e
                            LEFT JOIN payments.payment p
                                ON p.provider = e.provider AND p.provider_payment_id = e.provider_payment_id
                            WHERE e.status = 'QUARANTINED' AND e.event_type = 'payment.captured'
                              AND e.reported_amount_minor IS NOT NULL AND e.reported_currency IS NOT NULL
                              AND (p.status = 'CAPTURED' AND p.amount_minor = e.reported_amount_minor
                                   AND p.currency = e.reported_currency AND e.reason_code <> 'SECOND_CAPTURE')
                                  IS NOT TRUE) AS captures
                        GROUP BY reported_currency
                        ORDER BY reported_currency""")
                .query((row, number) -> new Total(
                        row.getString("currency"),
                        row.getBigDecimal("amount_minor").toBigIntegerExact()))
                .list();
        var unclear = database.sql("""
                        SELECT count(*) FROM payments.provider_event
                        WHERE status = 'QUARANTINED'
                          AND (event_type IS NULL
                              OR event_type NOT IN ('payment.authorized', 'payment.failed', 'payment.captured')
                              OR (event_type = 'payment.captured'
                                  AND (reported_amount_minor IS NULL OR reported_currency IS NULL)))""").query(Long.class).single();
        var events = database.sql("""
                        SELECT e.id, e.provider, e.webhook_id, e.reason_code, e.last_error, e.event_type,
                               e.provider_payment_id, e.reported_amount_minor, e.reported_currency, e.occurred_at,
                               p.status AS payment_status, e.attempts, e.received_at
                        FROM payments.provider_event e
                        LEFT JOIN payments.payment p
                            ON p.provider = e.provider AND p.provider_payment_id = e.provider_payment_id
                        WHERE e.status = 'QUARANTINED'
                        ORDER BY e.received_at, e.id
                        LIMIT ? OFFSET ?""")
                .params(LONGEST_LIST, offset)
                .query(Event.class)
                .list();
        return new Overview(count, totals, unclear, events);
    }
}
