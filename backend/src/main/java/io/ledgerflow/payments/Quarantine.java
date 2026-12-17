package io.ledgerflow.payments;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Events that need a person, and the captured money behind them: in suspense, or not in the books at all. */
@Component
class Quarantine {

    private static final int LONGEST_LIST = 100;

    /**
     * @param paymentId the payment the event is about; null, like the next two, if there is no such payment
     * @param registeredAmountMinor what we expected. Compare it with the reported amount before accepting that.
     * @param inSuspense whether the money it reports is booked as unmatched, for this event or another about the same
     */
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
            UUID paymentId,
            Long registeredAmountMinor,
            String paymentStatus,
            boolean inSuspense,
            int attempts,
            Instant receivedAt) {}

    /** The sum of many 64-bit amounts can be larger than 64 bits, and this view must never fail because of a number. */
    record Total(String currency, BigInteger amountMinor) {}

    /**
     * @param count all quarantined events, also those that are not in the list
     * @param capturesInSuspense money that is in the books as unmatched, because we do not know whose it is
     * @param capturesNotInLedger money the provider says it captured and that is not in the books at all: other
     *     currencies, events whose booking failed or that ended because of a bug, and events from before the suspense
     *     account, which a requeue books. Events that say the same are counted once, and captures
     *     that were posted after all are left out.
     * @param unclear events that may also be about money but are not in that sum: unreadable ones, types we do not
     *     support, and captures without a readable amount
     * @param events at most 100, the oldest first
     */
    record Overview(
            long count,
            List<Total> capturesInSuspense,
            List<Total> capturesNotInLedger,
            long unclear,
            List<Event> events) {}

    /**
     * Whether the money that an event e reports is in suspense. The same columns as in unmatched_capture_one_per_capture.
     * Two separate conditions, so that each can use an index: IS NOT DISTINCT FROM cannot.
     */
    private static final String IN_SUSPENSE = """
            (e.event_type = 'payment.captured'
             AND CASE WHEN e.provider_payment_id IS NULL
                 THEN EXISTS (SELECT FROM payments.unmatched_capture u
                              WHERE u.unreadable_in_event = e.id AND u.released_at IS NULL)
                 ELSE EXISTS (SELECT FROM payments.unmatched_capture u
                              WHERE u.provider = e.provider AND u.provider_payment_id = e.provider_payment_id
                                AND u.occurred_at IS NOT DISTINCT FROM e.occurred_at
                                AND u.amount_minor = e.reported_amount_minor AND u.currency = e.reported_currency
                                AND u.released_at IS NULL)
                 END)""";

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
        var inSuspense = totals("""
                SELECT currency, sum(amount_minor) AS amount_minor FROM payments.unmatched_capture
                WHERE released_at IS NULL GROUP BY currency ORDER BY currency""");
        // An unreadable payment id is NULL, and DISTINCT takes two NULLs for the same payment. Hence the event id.
        // A capture at another time is other money, although its payment is in the ledger with the same amount. This
        // has
        // to be the same rule as in Payment.isCapturedWith.
        var notInLedger = totals("""
                        SELECT reported_currency AS currency, sum(reported_amount_minor) AS amount_minor
                        FROM (
                            SELECT DISTINCT e.provider, coalesce(e.provider_payment_id, e.id::text), e.occurred_at,
                                   e.reported_currency, e.reported_amount_minor
                            FROM payments.provider_event e
                            LEFT JOIN payments.payment p
                                ON p.provider = e.provider AND p.provider_payment_id = e.provider_payment_id
                            WHERE e.status = 'QUARANTINED' AND e.event_type = 'payment.captured'
                              AND e.reported_amount_minor IS NOT NULL AND e.reported_currency IS NOT NULL
                              AND (p.status = 'CAPTURED' AND p.captured_amount_minor = e.reported_amount_minor
                                   AND p.currency = e.reported_currency
                                   AND (e.occurred_at IS NULL OR e.occurred_at = p.captured_at))
                                  IS NOT TRUE
                              AND NOT %s) AS captures
                        GROUP BY reported_currency
                        ORDER BY reported_currency""".formatted(IN_SUSPENSE));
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
                               p.id AS payment_id, p.amount_minor AS registered_amount_minor, p.status AS payment_status,
                               %s AS in_suspense, e.attempts, e.received_at
                        FROM payments.provider_event e
                        LEFT JOIN payments.payment p
                            ON p.provider = e.provider AND p.provider_payment_id = e.provider_payment_id
                        WHERE e.status = 'QUARANTINED'
                        ORDER BY e.received_at, e.id
                        LIMIT ? OFFSET ?""".formatted(IN_SUSPENSE))
                .params(LONGEST_LIST, offset)
                .query(Event.class)
                .list();
        return new Overview(count, inSuspense, notInLedger, unclear, events);
    }

    private List<Total> totals(String sql) {
        return database.sql(sql)
                .query((row, number) -> new Total(
                        row.getString("currency"),
                        row.getBigDecimal("amount_minor").toBigIntegerExact()))
                .list();
    }
}
