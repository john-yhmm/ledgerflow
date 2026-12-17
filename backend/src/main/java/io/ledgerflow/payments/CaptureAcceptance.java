package io.ledgerflow.payments;

import io.ledgerflow.audit.AuditLog;
import io.ledgerflow.audit.OperatorAction;
import io.ledgerflow.payments.Inbox.Quarantined;
import io.ledgerflow.shared.Money;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Lets an operator decide that a reported capture belongs to its payment although the amount differs. The registered
 * amount stays as it is; the payment is captured with the amount that really arrived.
 */
@Service
class CaptureAcceptance {

    private static final Logger log = LoggerFactory.getLogger(CaptureAcceptance.class);

    private final Inbox inbox;
    private final Payments payments;
    private final Suspense suspense;
    private final CaptureRecorder captures;
    private final AuditLog audit;

    CaptureAcceptance(Inbox inbox, Payments payments, Suspense suspense, CaptureRecorder captures, AuditLog audit) {
        this.inbox = inbox;
        this.payments = payments;
        this.suspense = suspense;
        this.captures = captures;
        this.audit = audit;
    }

    /**
     * Payment, suspense, capture entry, notification, the end of the event and the audit row are one transaction.
     *
     * @param confirmedAmountMinor the amount as the operator wrote it down. It must be the reported one.
     */
    @Transactional
    void accept(UUID eventId, long confirmedAmountMinor, String reason, String operator) {
        // Locks in the usual order: the event, the reports about the payment, the payment.
        var event = inbox.lockQuarantined(eventId)
                .orElseThrow(() ->
                        inbox.exists(eventId) ? PaymentProblem.eventNotQuarantined() : PaymentProblem.eventNotFound());
        if (!canBeAccepted(event)) {
            throw PaymentProblem.eventCannotBeAccepted();
        }
        if (event.facts().amountMinor() != confirmedAmountMinor) {
            throw PaymentProblem.amountNotConfirmed();
        }
        suspense.lock(event.provider(), event.facts());
        var payment = payments.findByProviderAndProviderPaymentId(
                        event.provider(), event.facts().paymentId())
                .orElseThrow(PaymentProblem::notFound);
        if (!payment.accept(Money.thb(confirmedAmountMinor), event.facts().occurredAt())) {
            throw PaymentProblem.alreadyCaptured();
        }
        captures.record(payment, event.correlationId());
        inbox.markAccepted(eventId);
        audit.record(operator, OperatorAction.CAPTURE_ACCEPTED, eventId, reason);
        log.atInfo()
                .addKeyValue("correlationId", event.correlationId())
                .addKeyValue("eventId", eventId)
                .addKeyValue("paymentId", payment.id())
                .log("Accepting a capture with another amount than registered");
    }

    /**
     * AMOUNT_MISMATCH means that the report is clear and its payment is known. Only amount or currency differ. Events from
     * older versions may lack their time; a requeue reads it again.
     */
    private static boolean canBeAccepted(Quarantined event) {
        return Reason.AMOUNT_MISMATCH.name().equals(event.reasonCode())
                && Suspense.BOOKED_CURRENCY.equals(event.facts().currency())
                && event.facts().occurredAt() != null;
    }
}
