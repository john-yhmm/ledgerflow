package io.ledgerflow.payments;

import io.ledgerflow.ledger.Ledger;
import io.ledgerflow.ledger.PaymentCapture;
import io.ledgerflow.messaging.CapturedPayment;
import io.ledgerflow.messaging.Outbox;
import io.ledgerflow.payments.EventReader.Understood;
import io.ledgerflow.payments.Inbox.Claim;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies one event. Payment, journal entry, outbox event and the end of the event are one transaction: all of it
 * happens or none of it.
 *
 * <p>This is a class of its own because {@code @Transactional} works only when the call comes from another object, and
 * because the caller must also see a failure of the commit, which happens after the last line here.
 */
@Component
class EventProcessor {

    enum Result {
        DONE,
        /** Another worker is processing this event, has finished it, or has claimed it after us. */
        NOT_AVAILABLE,
        /** Nothing was changed. The payment may still be registered later. */
        PAYMENT_UNKNOWN
    }

    private final Inbox inbox;
    private final Payments payments;
    private final Ledger ledger;
    private final Outbox outbox;

    EventProcessor(Inbox inbox, Payments payments, Ledger ledger, Outbox outbox) {
        this.inbox = inbox;
        this.payments = payments;
        this.ledger = ledger;
        this.outbox = outbox;
    }

    @Transactional
    Result process(Claim claim, Understood event) {
        // Locks are always taken in this order: the event, then the payment.
        if (!inbox.lock(claim)) {
            return Result.NOT_AVAILABLE;
        }
        // The payment is locked before its status is read. Two events for one payment therefore run one after the
        // other, and the second one sees what the first one did.
        var found = payments.findByProviderAndProviderPaymentId(
                claim.provider(), event.facts().paymentId());
        if (found.isEmpty()) {
            return Result.PAYMENT_UNKNOWN;
        }
        var payment = found.get();
        switch (payment.apply(event.report())) {
            case CHANGED -> {
                // Now and not at commit: the outbox event carries the new version.
                payments.saveAndFlush(payment);
                if (payment.status() == PaymentStatus.CAPTURED) {
                    recordCapture(claim, payment);
                }
                inbox.markProcessed(claim, event.facts());
            }
            case UNCHANGED -> inbox.ignore(claim, event.facts(), reasonToIgnore(event, payment));
            case WRONG_AMOUNT -> inbox.quarantine(claim, event.facts(), Reason.AMOUNT_MISMATCH, null);
            case SECOND_CAPTURE -> inbox.quarantine(claim, event.facts(), Reason.SECOND_CAPTURE, null);
        }
        return Result.DONE;
    }

    /** CAPTURED is the highest rank, so a payment gets here once. */
    private void recordCapture(Claim claim, Payment payment) {
        ledger.postPaymentCapture(new PaymentCapture(
                payment.id(), payment.expectedAmount(), payment.capturedAt(), claim.correlationId()));
        outbox.announce(new CapturedPayment(
                payment.id(),
                payment.orderReference(),
                payment.expectedAmount(),
                payment.capturedAt(),
                payment.version(),
                claim.correlationId()));
    }

    /** A failure after a capture is harmless for us, but odd enough to be able to count. */
    private static Reason reasonToIgnore(Understood event, Payment payment) {
        return event.report() instanceof ProviderReport.Failed && payment.status() == PaymentStatus.CAPTURED
                ? Reason.FAILED_AFTER_CAPTURE
                : Reason.NOTHING_NEW;
    }
}
