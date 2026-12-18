/** Sellers, orders and their items, and the one expected payment of each order. */
@ApplicationModule(allowedDependencies = {"payments", "audit", "shared"})
package io.ledgerflow.orders;

import org.springframework.modulith.ApplicationModule;
