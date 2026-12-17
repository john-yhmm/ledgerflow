package io.ledgerflow.payments;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.Repository;

interface Payments extends Repository<Payment, UUID> {

    Payment saveAndFlush(Payment payment);

    Optional<Payment> findById(UUID id);

    /** Locks the row until the end of the transaction. Must be the first read of the payment in it. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Payment> findByProviderAndProviderPaymentId(String provider, String providerPaymentId);

    /** As above. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Payment> findWithLockById(UUID id);
}
