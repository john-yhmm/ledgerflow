package io.ledgerflow.messaging;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the relay in one thread. Switched off in tests, which call the relay themselves. */
@Component
@ConditionalOnBooleanProperty(name = "ledgerflow.workers.enabled", matchIfMissing = true)
class RelaySchedule {

    /** Limits one run, so that a long queue cannot keep the application from shutting down. */
    private static final int EVENTS_PER_RUN = 100;

    private final OutboxRelay relay;

    RelaySchedule(OutboxRelay relay) {
        this.relay = relay;
    }

    @Scheduled(fixedDelayString = "${ledgerflow.workers.poll-interval}")
    void publishDueEvents() {
        for (var handled = 0; handled < EVENTS_PER_RUN; handled++) {
            if (!relay.publishNext()) {
                return;
            }
        }
    }
}
