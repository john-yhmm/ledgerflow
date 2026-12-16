/** Expected payments, their state, and the events the provider sends about them. */
@ApplicationModule(allowedDependencies = {"ledger", "messaging", "audit", "shared"})
package io.ledgerflow.payments;

import org.springframework.modulith.ApplicationModule;
