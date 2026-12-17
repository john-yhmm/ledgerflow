package io.ledgerflow.payments;

import io.ledgerflow.messaging.CapturedPayment;
import io.ledgerflow.messaging.Outbox;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Everything that belongs to a payment becoming CAPTURED, whoever decided it: the provider's report or an operator. */
@Component
class CaptureRecorder {

    private final Payments payments;
    private final Suspense suspense;
    private final Outbox outbox;

    CaptureRecorder(Payments payments, Suspense suspense, Outbox outbox) {
        this.payments = payments;
        this.suspense = suspense;
        this.outbox = outbox;
    }

    /** CAPTURED is the highest rank, so a payment gets here once. The caller holds the locks. */
    @Transactional(propagation = Propagation.MANDATORY)
    void record(Payment payment, UUID correlationId) {
        // Now and not at commit: the outbox event carries the new version.
        payments.saveAndFlush(payment);
        suspense.postCapture(payment, correlationId);
        outbox.announce(new CapturedPayment(
                payment.id(),
                payment.orderReference(),
                payment.capturedAmount(),
                payment.capturedAt(),
                payment.version(),
                correlationId));
    }
}
