package io.ledgerflow.payments;

import io.ledgerflow.audit.AuditLog;
import io.ledgerflow.audit.OperatorAction;
import io.ledgerflow.shared.Money;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class PaymentRegistration {

    private final Providers providers;
    private final Payments payments;
    private final AuditLog audit;

    PaymentRegistration(Providers providers, Payments payments, AuditLog audit) {
        this.providers = providers;
        this.payments = payments;
        this.audit = audit;
    }

    /**
     * There is no check for an existing payment before the insert. Two requests could both pass such a check; the unique
     * constraint decides, and it is enough.
     */
    @Transactional
    Payment register(String provider, String providerPaymentId, String orderReference, Money amount, String operator) {
        if (!providers.knows(provider)) {
            throw PaymentProblem.unknownProvider();
        }
        var payment = Payment.expect(provider, providerPaymentId, orderReference, amount);
        try {
            payments.saveAndFlush(payment);
        } catch (DataIntegrityViolationException e) {
            if (violates(e, "payment_one_per_provider_payment")) {
                throw PaymentProblem.alreadyRegistered(e);
            }
            throw e;
        }
        audit.record(operator, OperatorAction.PAYMENT_REGISTERED, payment.id(), null);
        return payment;
    }

    /** Spring reports every broken constraint of a JPA write with the same exception, so the name has to be checked. */
    private static boolean violates(DataIntegrityViolationException failure, String constraint) {
        return failure.getCause() instanceof ConstraintViolationException violation
                && constraint.equals(violation.getConstraintName());
    }
}
