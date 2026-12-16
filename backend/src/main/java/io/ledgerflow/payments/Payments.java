package io.ledgerflow.payments;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.repository.Repository;

interface Payments extends Repository<Payment, UUID> {

    Payment saveAndFlush(Payment payment);

    Optional<Payment> findById(UUID id);
}
