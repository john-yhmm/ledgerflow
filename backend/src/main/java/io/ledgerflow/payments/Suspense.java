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
    private static final String BOOKED_CURRENCY = "THB";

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
            var timeIsUsable = EventReader.problemWithTime(facts.occurredAt(), claim.receivedAt()) == null;
            if (!isCaptured(claim.provider(), facts, timeIsUsable)) {
                book(claim, facts, timeIsUsable);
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

    private boolean isCaptured(String provider, EventFacts facts, boolean timeIsUsable) {
        return facts.paymentId() != null
                && payments.findByProviderAndProviderPaymentId(provider, facts.paymentId())
                        .filter(payment -> payment.isCapturedWith(
                                Money.thb(facts.amountMinor()), timeIsUsable ? facts.occurredAt() : null))
                        .isPresent();
    }

    /** Several webhooks may report one capture. The unique key decides which of them books it. */
    private void book(Claim claim, EventFacts facts, boolean timeIsUsable) {
        var id = UUID.randomUUID();
        var isNew = database.sql("""
                        INSERT INTO payments.unmatched_capture
                            (id, provider, provider_payment_id, unreadable_in_event, occurred_at, time_is_usable,
                             amount_minor, currency)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT ON CONSTRAINT unmatched_capture_one_per_capture DO NOTHING""")
                        .params(
                                id,
                                claim.provider(),
                                facts.paymentId(),
                                facts.paymentId() == null ? claim.id() : null,
                                utc(facts.occurredAt()),
                                timeIsUsable,
                                facts.amountMinor(),
                                facts.currency())
                        .update()
                == 1;
        if (isNew) {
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
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void postCapture(Payment payment, UUID correlationId) {
        var capture = payment.asCapture(correlationId);
        var released = release(payment);
        if (released.isEmpty()) {
            ledger.postPaymentCapture(capture);
        } else {
            ledger.postCaptureFromSuspense(capture, released);
        }
    }

    /** A capture at another time stays in suspense: the customer may have been charged twice. */
    private List<UUID> release(Payment payment) {
        var amount = payment.expectedAmount();
        return database.sql("""
                        UPDATE payments.unmatched_capture
                        SET released_at = now()
                        WHERE provider = ? AND provider_payment_id = ? AND amount_minor = ? AND currency = ?
                          AND (occurred_at = ? OR NOT time_is_usable) AND released_at IS NULL
                        RETURNING id""")
                .params(
                        payment.provider(),
                        payment.providerPaymentId(),
                        amount.minorUnits(),
                        amount.currency().getCurrencyCode(),
                        utc(payment.capturedAt()))
                .query(UUID.class)
                .list();
    }

    private static OffsetDateTime utc(Instant time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }
}
