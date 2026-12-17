package io.ledgerflow.payments;

import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the inbox worker. Switched off in tests, which call the worker themselves. */
@Component
@ConditionalOnBooleanProperty(name = "ledgerflow.workers.enabled", matchIfMissing = true)
class InboxSchedule {

    /** Ends a run even if there is more to do, so that a long queue cannot keep the application from shutting down. */
    private static final Duration LONGEST_RUN = Duration.ofSeconds(5);

    private final InboxWorker worker;

    InboxSchedule(InboxWorker worker) {
        this.worker = worker;
    }

    /** Scheduled twice on purpose: each annotation is a schedule of its own, so two threads take events. */
    @Scheduled(fixedDelayString = "${ledgerflow.workers.poll-interval}")
    @Scheduled(fixedDelayString = "${ledgerflow.workers.poll-interval}")
    void processDueEvents() {
        var start = System.nanoTime();
        while (worker.processNext() && System.nanoTime() - start < LONGEST_RUN.toNanos()) {}
    }
}
