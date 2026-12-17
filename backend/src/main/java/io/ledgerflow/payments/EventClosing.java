package io.ledgerflow.payments;

import io.ledgerflow.audit.AuditLog;
import io.ledgerflow.audit.OperatorAction;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Lets an operator decide that a quarantined event will never be processed. For captured money this means that the
 * provider does not owe it to us: it was never captured, or it has been given back. We cannot check that.
 */
@Service
class EventClosing {

    private static final Logger log = LoggerFactory.getLogger(EventClosing.class);

    private final Inbox inbox;
    private final Suspense suspense;
    private final AuditLog audit;

    EventClosing(Inbox inbox, Suspense suspense, AuditLog audit) {
        this.inbox = inbox;
        this.suspense = suspense;
        this.audit = audit;
    }

    /**
     * The end of the event, its money leaving suspense and the audit row are one transaction. It cannot be undone.
     *
     * @param confirmedAmountMinor the amount as the operator wrote it down. It must be the reported one, or null if the
     *     event reports none.
     */
    @Transactional
    void close(UUID eventId, Long confirmedAmountMinor, String reason, String operator) {
        var event = inbox.lockQuarantined(eventId)
                .orElseThrow(() ->
                        inbox.exists(eventId) ? PaymentProblem.eventNotQuarantined() : PaymentProblem.eventNotFound());
        if (!Objects.equals(event.facts().amountMinor(), confirmedAmountMinor)) {
            throw PaymentProblem.amountNotConfirmed();
        }
        // Locks in the usual order: the event, then the reports about the payment.
        suspense.lock(event.provider(), event.facts());
        inbox.markClosed(eventId);
        suspense.withdraw(eventId, event.correlationId());
        audit.record(operator, OperatorAction.PROVIDER_EVENT_CLOSED, eventId, reason);
        log.atInfo()
                .addKeyValue("correlationId", event.correlationId())
                .addKeyValue("eventId", eventId)
                .log("Closing an event without processing it");
    }
}
