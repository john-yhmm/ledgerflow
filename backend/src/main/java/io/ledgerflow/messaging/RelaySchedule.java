package io.ledgerflow.messaging;

import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the relay in one thread. Switched off in tests, which call the relay themselves. */
@Component
@ConditionalOnBooleanProperty(name = "ledgerflow.workers.enabled", matchIfMissing = true)
class RelaySchedule {

    /** Ends a run even if there is more to do, so that a long queue cannot keep the application from shutting down. */
    private static final Duration LONGEST_RUN = Duration.ofSeconds(5);

    private final OutboxRelay relay;

    RelaySchedule(OutboxRelay relay) {
        this.relay = relay;
    }

    @Scheduled(fixedDelayString = "${ledgerflow.workers.poll-interval}")
    void publishDueEvents() {
        var start = System.nanoTime();
        while (relay.publishNext() && System.nanoTime() - start < LONGEST_RUN.toNanos()) {}
    }
}
