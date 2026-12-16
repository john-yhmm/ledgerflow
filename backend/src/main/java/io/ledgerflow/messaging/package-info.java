/** The outbox and the signed notifications sent from it. */
@ApplicationModule(allowedDependencies = {"audit", "shared"})
package io.ledgerflow.messaging;

import org.springframework.modulith.ApplicationModule;
