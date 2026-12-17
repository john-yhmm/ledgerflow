package io.ledgerflow.payments;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the inbox worker. Switched off in tests, which call the worker themselves. */
@Component
@ConditionalOnBooleanProperty(name = "ledgerflow.workers.enabled", matchIfMissing = true)
class InboxSchedule {

    /** Limits one run, so that a long queue cannot keep the application from shutting down. */
    private static final int EVENTS_PER_RUN = 100;

    private final InboxWorker worker;

    InboxSchedule(InboxWorker worker) {
        this.worker = worker;
    }

    /** Scheduled twice on purpose: each annotation is a schedule of its own, so two threads take events. */
    @Scheduled(fixedDelayString = "${ledgerflow.workers.poll-interval}")
    @Scheduled(fixedDelayString = "${ledgerflow.workers.poll-interval}")
    void processDueEvents() {
        for (var handled = 0; handled < EVENTS_PER_RUN; handled++) {
            if (!worker.processNext()) {
                return;
            }
        }
    }
}
