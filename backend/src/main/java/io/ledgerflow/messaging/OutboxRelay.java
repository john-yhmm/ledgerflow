package io.ledgerflow.messaging;

import io.ledgerflow.messaging.OutboxQueue.Claim;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.Level;
import org.springframework.stereotype.Component;

/**
 * Delivers outbox events at least once. If the process dies after the merchant accepted and before that is recorded, the
 * event is sent again with the same id. There is no way around this: the two systems have no common transaction. The
 * merchant has to recognise the id.
 */
@Component
class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxQueue queue;
    private final MerchantClient merchant;

    OutboxRelay(OutboxQueue queue, MerchantClient merchant) {
        this.queue = queue;
        this.merchant = merchant;
    }

    /**
     * Not a transaction: the claim is committed before the call, so that no connection or lock is held while we wait for
     * somebody else's server.
     *
     * @return false if no event was due
     */
    boolean publishNext() {
        var claim = queue.claimNext();
        claim.ifPresent(this::publish);
        return claim.isPresent();
    }

    private void publish(Claim claim) {
        try (var _ = MDC.putCloseable("correlationId", claim.correlationId().toString())) {
            if (claim.isBeyondLimit()) {
                // The last allowed attempt never reported back.
                queue.giveUp(claim, null);
                log.atError().addKeyValue("eventId", claim.id()).log("Notification given up");
                return;
            }
            var problem = merchant.send(claim);
            if (problem.isEmpty()) {
                queue.markPublished(claim);
                log.atInfo().addKeyValue("eventId", claim.id()).log("Notification delivered");
            } else if (queue.recordFailure(claim, problem.get())) {
                log.atLevel(claim.isLast() ? Level.ERROR : Level.WARN)
                        .addKeyValue("eventId", claim.id())
                        .addKeyValue("attempt", claim.attempts())
                        .addKeyValue("problem", problem.get())
                        .log(claim.isLast() ? "Notification given up" : "Notification not delivered");
            }
        } catch (RuntimeException e) {
            // Nothing is lost: the claim expires and the event is taken again.
            log.atError().addKeyValue("eventId", claim.id()).setCause(e).log("Notification failed unexpectedly");
        }
    }
}
