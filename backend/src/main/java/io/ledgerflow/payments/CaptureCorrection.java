package io.ledgerflow.payments;

import io.ledgerflow.audit.AuditLog;
import io.ledgerflow.audit.OperatorAction;
import io.ledgerflow.ledger.Ledger;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Repairs the journal entry of a captured payment. The payment says what happened, and the ledger decides how that is
 * posted; the operator supplies neither accounts nor amounts.
 */
@Service
class CaptureCorrection {

    private static final Logger log = LoggerFactory.getLogger(CaptureCorrection.class);

    private final Payments payments;
    private final Ledger ledger;
    private final AuditLog audit;

    CaptureCorrection(Payments payments, Ledger ledger, AuditLog audit) {
        this.payments = payments;
        this.ledger = ledger;
        this.audit = audit;
    }

    /**
     * Reversal, new entry and audit row are one transaction. Repeating the request is harmless: the second one finds a
     * correct entry and is refused.
     */
    @Transactional
    void correct(UUID paymentId, String reason, String operator) {
        // Locked before the entry is read. Of two corrections at once, the second one sees what the first one did.
        var payment = payments.findWithLockById(paymentId).orElseThrow(PaymentProblem::notFound);
        if (payment.status() != PaymentStatus.CAPTURED) {
            throw PaymentProblem.notCaptured();
        }
        var correlationId = UUID.randomUUID();
        var wrongEntry = ledger.correctPaymentCapture(payment.asCapture(correlationId))
                .orElseThrow(PaymentProblem::entryAlreadyCorrect);
        audit.record(operator, OperatorAction.CAPTURE_ENTRY_CORRECTED, wrongEntry, reason);
        log.atInfo()
                .addKeyValue("correlationId", correlationId)
                .addKeyValue("paymentId", paymentId)
                .addKeyValue("wrongEntryId", wrongEntry)
                .log("Posting a correction of a capture entry");
    }
}
