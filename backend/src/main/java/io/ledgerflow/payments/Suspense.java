package io.ledgerflow.payments;

import io.ledgerflow.ledger.Ledger;
import io.ledgerflow.ledger.UnmatchedCapture;
import io.ledgerflow.payments.Inbox.Claim;
import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps captured money in the books while nobody knows which payment it belongs to, and moves it to the payment once
 * that is known.
 */
@Component
class Suspense {

    /** The ledger has no accounts in other currencies. Such captures are only in the operator's list. */
    static final String BOOKED_CURRENCY = "THB";

    /**
     * A capture at another time is other money, because the customer may have been charged twice. This also holds for a
     * time that cannot be true: the same capture always has the same time. Only without any time, payment and amount have
     * to be enough.
     */
    private static final String MONEY_OF_PAYMENT = """
            provider = ? AND provider_payment_id = ? AND amount_minor = ? AND currency = ?
            AND (occurred_at = ? OR occurred_at IS NULL)""";

    private final JdbcClient database;
    private final Inbox inbox;
    private final Payments payments;
    private final Ledger ledger;

    Suspense(JdbcClient database, Inbox inbox, Payments payments, Ledger ledger) {
        this.database = database;
        this.inbox = inbox;
        this.payments = payments;
        this.ledger = ledger;
    }

    /**
     * Quarantines an event. If it reports captured money that is not in the books yet, the money is booked to suspense in
     * the same transaction. Does nothing if the event was finished or claimed again in the meantime.
     *
     * <p>Not for {@link Reason#DATABASE_REJECTED}: that is a bug, and the money may be in the books already.
     */
    @Transactional
    void quarantine(Claim claim, EventFacts facts, Reason reason, String error) {
        if (inbox.quarantine(claim, facts, reason, error) && reportsMoneyWeCanBook(facts)) {
            lock(claim.provider(), facts);
            if (!isCaptured(claim.provider(), facts)) {
                book(claim, facts);
            }
        }
    }

    /**
     * Lets only one transaction at a time decide where the money of a payment belongs: to the payment or to suspense.
     * Held until the end of the transaction.
     *
     * <p>The lock on the payment row is not enough. While a payment is not registered there is no row, so one worker could
     * book its money to suspense while another captures it, and neither would see the other. PostgreSQL's advisory locks
     * need no row. Two different payments may share a lock by chance; then one of them waits for nothing.
     *
     * <p>Locks are always taken in this order: the event, this one, the payment.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void lock(String provider, EventFacts facts) {
        if (facts.paymentId() != null) {
            database.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(? || ':' || ?, 0))")
                    .params(provider, facts.paymentId())
                    .query(Integer.class)
                    .single();
        }
    }

    private static boolean reportsMoneyWeCanBook(EventFacts facts) {
        return EventReader.CAPTURED.equals(facts.type())
                && facts.amountMinor() != null
                && BOOKED_CURRENCY.equals(facts.currency());
    }

    private boolean isCaptured(String provider, EventFacts facts) {
        return facts.paymentId() != null
                && payments.findByProviderAndProviderPaymentId(provider, facts.paymentId())
                        .filter(payment -> payment.isCapturedWith(Money.thb(facts.amountMinor()), facts.occurredAt()))
                        .isPresent();
    }

    /** Several webhooks may report one capture. The unique key decides which of them books it. */
    private void book(Claim claim, EventFacts facts) {
        var id = UUID.randomUUID();
        var isNew = database.sql("""
                        INSERT INTO payments.unmatched_capture
                            (id, provider, provider_payment_id, unreadable_in_event, occurred_at, amount_minor,
                             currency)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT ON CONSTRAINT unmatched_capture_one_per_capture DO NOTHING""")
                        .params(
                                id,
                                claim.provider(),
                                facts.paymentId(),
                                facts.paymentId() == null ? claim.id() : null,
                                utc(facts.occurredAt()),
                                facts.amountMinor(),
                                facts.currency())
                        .update()
                == 1;
        if (isNew) {
            var timeIsUsable = EventReader.problemWithTime(facts.occurredAt(), claim.receivedAt()) == null;
            ledger.postUnmatchedCapture(new UnmatchedCapture(
                    id,
                    Money.thb(facts.amountMinor()),
                    timeIsUsable ? facts.occurredAt() : claim.receivedAt(),
                    claim.correlationId()));
        }
    }

    /**
     * Posts the capture of a payment that has just become CAPTURED. If the same money is in suspense, it leaves suspense
     * in the same step. The caller holds both locks, on the reports and on the payment.
     *
     * <p>Money whose events were closed has left suspense already. It was in the books from its capture until then, so it
     * must not count for those days again either.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void postCapture(Payment payment, UUID correlationId) {
        var capture = payment.asCapture(correlationId);
        if (wasEverInSuspense(payment)) {
            ledger.postCaptureFromSuspense(capture, release(payment));
        } else {
            ledger.postPaymentCapture(capture);
        }
    }

    private static List<Object> moneyOf(Payment payment) {
        var amount = payment.capturedAmount();
        return List.of(
                payment.provider(),
                payment.providerPaymentId(),
                amount.minorUnits(),
                amount.currency().getCurrencyCode(),
                utc(payment.capturedAt()));
    }

    private boolean wasEverInSuspense(Payment payment) {
        return database.sql("SELECT EXISTS (SELECT FROM payments.unmatched_capture WHERE " + MONEY_OF_PAYMENT + ")")
                .params(moneyOf(payment))
                .query(Boolean.class)
                .single();
    }

    private List<UUID> release(Payment payment) {
        return database.sql("UPDATE payments.unmatched_capture SET released_at = now() WHERE " + MONEY_OF_PAYMENT
                        + " AND released_at IS NULL RETURNING id")
                .params(moneyOf(payment))
                .query(UUID.class)
                .list();
    }

    /**
     * Takes the money that a closed event reports out of suspense, unless another open event reports the same capture:
     * then nobody has decided about the money yet. The caller holds the lock on the reports and has closed the event.
     *
     * <p>The lock has to come first. Otherwise, two operators who close the last two events at the same moment would each
     * see the other event as open, and the money would stay without any event that asks about it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void withdraw(UUID closedEvent, UUID correlationId) {
        database.sql("""
                        UPDATE payments.unmatched_capture u
                        SET released_at = now()
                        FROM payments.provider_event e
                        WHERE e.id = ? AND e.event_type = 'payment.captured' AND u.released_at IS NULL
                          AND (u.unreadable_in_event = e.id OR (%1$s))
                          AND NOT EXISTS (
                              SELECT FROM payments.provider_event other
                              WHERE other.status IN ('RECEIVED', 'QUARANTINED') AND other.event_type = e.event_type
                                AND %2$s)
                        RETURNING u.id""".formatted(sameCapture("e"), sameCapture("other")))
                .param(closedEvent)
                .query(UUID.class)
                .list()
                .forEach(id -> ledger.withdrawUnmatchedCapture(id, correlationId));
    }

    /**
     * Whether an event reports the unmatched capture u. The same columns as in unmatched_capture_one_per_capture. Never
     * true without a readable payment id: such a capture belongs to its event alone.
     */
    static String sameCapture(String event) {
        return """
                u.provider = %1$s.provider AND u.provider_payment_id = %1$s.provider_payment_id
                AND u.occurred_at IS NOT DISTINCT FROM %1$s.occurred_at
                AND u.amount_minor = %1$s.reported_amount_minor AND u.currency = %1$s.reported_currency""".formatted(event);
    }

    private static OffsetDateTime utc(Instant time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }
}
