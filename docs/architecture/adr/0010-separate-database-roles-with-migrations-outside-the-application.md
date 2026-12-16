# 0010. Separate database roles, with migrations outside the application

Status: accepted, 2026-12-17

## Context

Triggers stop protecting the ledger if the attacker can drop them.

## Decision

`ledgerflow_owner` owns the tables and is used only by the Flyway Maven plugin. `ledgerflow_app` runs the application with the few privileges it needs. The application refuses to start if it is able to change the journal.

## Alternatives rejected

- **Flyway at application start-up.** Convenient and common. The running application would then hold a password that can disable every protection in ADR 0004.
- **One role.** The immutability rules would be advice.

## Consequences

Deployment has an extra step. Each migration must grant privileges explicitly, and tests run as the application role so that a missing grant is noticed.
