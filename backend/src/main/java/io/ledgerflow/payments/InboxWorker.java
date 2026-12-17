package io.ledgerflow.payments;

import io.ledgerflow.payments.EventReader.Irrelevant;
import io.ledgerflow.payments.EventReader.Understood;
import io.ledgerflow.payments.EventReader.Unusable;
import io.ledgerflow.payments.Inbox.Claim;
import java.sql.SQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/** Takes one event from the inbox and brings it to an end, or leaves it to be tried again. */
@Component
class InboxWorker {

    private static final Logger log = LoggerFactory.getLogger(InboxWorker.class);

    private final Inbox inbox;
    private final Suspense suspense;
    private final EventProcessor processor;

    InboxWorker(Inbox inbox, Suspense suspense, EventProcessor processor) {
        this.inbox = inbox;
        this.suspense = suspense;
        this.processor = processor;
    }

    /** @return false if no event was due */
    boolean processNext() {
        var claim = inbox.claimNext();
        claim.ifPresent(this::handle);
        return claim.isPresent();
    }

    private void handle(Claim claim) {
        try (var _ = MDC.putCloseable("correlationId", claim.correlationId().toString())) {
            var facts = EventFacts.NONE;
            try {
                var reading = EventReader.read(claim.body(), claim.receivedAt());
                facts = reading.facts();
                if (claim.isBeyondLimit()) {
                    // The last allowed attempt never reported back: it was killed, or it lost the database.
                    giveUp(claim, facts, null);
                    return;
                }
                switch (reading) {
                    case Unusable unusable -> suspense.quarantine(claim, facts, unusable.reason(), null);
                    case Irrelevant _ -> inbox.ignore(claim, facts, Reason.UNKNOWN_TYPE);
                    case Understood event -> apply(claim, event);
                }
            } catch (Throwable failure) {
                // Also errors such as a full heap: the attempt is counted already, and this thread must go on.
                handleFailure(claim, facts, failure);
            }
        }
    }

    private void apply(Claim claim, Understood event) {
        switch (processor.process(claim, event)) {
            case DONE ->
                log.atInfo()
                        .addKeyValue("eventId", claim.id())
                        .addKeyValue("eventType", event.facts().type())
                        .log("Event processed");
            case PAYMENT_UNKNOWN -> {
                log.atInfo().addKeyValue("eventId", claim.id()).log("Event waits for its payment to be registered");
                retryOrGiveUp(claim, event.facts(), "PAYMENT_NOT_REGISTERED");
            }
            case NOT_AVAILABLE -> {
                // Another worker has it.
            }
        }
    }

    private void handleFailure(Claim claim, EventFacts facts, Throwable failure) {
        var sqlState = sqlStateOf(failure);
        try {
            if (isPermanent(sqlState)) {
                log.error("The database rejected event {}. This is a bug and needs a person.", claim.id(), failure);
                inbox.quarantine(claim, facts, Reason.DATABASE_REJECTED, sqlState);
            } else {
                log.warn("Event {} failed at attempt {}", claim.id(), claim.attempts(), failure);
                retryOrGiveUp(
                        claim,
                        facts,
                        sqlState != null ? sqlState : failure.getClass().getSimpleName());
            }
        } catch (RuntimeException e) {
            // Nothing is lost: the claim expires and the event is taken again.
            log.error("The failure of event {} could not be recorded", claim.id(), e);
        }
    }

    private void retryOrGiveUp(Claim claim, EventFacts facts, String error) {
        if (claim.isLast()) {
            giveUp(claim, facts, error);
        } else {
            inbox.recordFailure(claim, facts, error);
        }
    }

    /** The event has to end here, even if its money cannot be booked. The operator's list then shows the gap. */
    private void giveUp(Claim claim, EventFacts facts, String error) {
        try {
            suspense.quarantine(claim, facts, Reason.ATTEMPTS_EXHAUSTED, error);
        } catch (RuntimeException e) {
            log.error("The money of event {} could not be booked to suspense", claim.id(), e);
            inbox.quarantine(claim, facts, Reason.ATTEMPTS_EXHAUSTED, error);
        }
    }

    /** Invalid data (22) and broken constraints (23) fail the same way every time. Everything else may pass. */
    private static boolean isPermanent(String sqlState) {
        return sqlState != null && (sqlState.startsWith("22") || sqlState.startsWith("23"));
    }

    private static String sqlStateOf(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
