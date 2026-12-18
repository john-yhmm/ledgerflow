package io.ledgerflow.payments;

import io.ledgerflow.shared.Money;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What other modules may ask of payments: expect a payment, as part of their own transaction. Everything that happens to
 * the payment afterwards, webhooks, ledger and notification, is the same as for a payment an operator registered.
 */
@Service
public class ExpectedPayments {

    /** @param orderReference stored with the payment and sent to the merchant. payments does not check it. */
    public record ExpectedPayment(String provider, String providerPaymentId, String orderReference, Money amount) {}

    private final PaymentRegistration registration;

    ExpectedPayments(PaymentRegistration registration) {
        this.registration = registration;
    }

    /**
     * Refuses an unknown provider, and a provider payment id that is registered already, with an error response the
     * caller may pass on. Writes the audit row PAYMENT_REGISTERED in the caller's transaction.
     *
     * @return the id of the payment
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID expect(ExpectedPayment payment, String operator) {
        return registration
                .register(
                        payment.provider(),
                        payment.providerPaymentId(),
                        payment.orderReference(),
                        payment.amount(),
                        operator)
                .id();
    }
}
