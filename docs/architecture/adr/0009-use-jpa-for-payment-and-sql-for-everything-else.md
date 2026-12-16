# 0009. Use JPA for Payment and SQL for everything else

Status: accepted, 2026-12-17

## Context

`Payment` is an object with behaviour. The ledger, inbox and outbox are defined by SQL semantics.

## Decision

Spring Data JPA manages `Payment`. Everything else uses `JdbcClient`. The locking query is the first read of the payment in a transaction, and the payment is flushed before the outbox row is written.

## Alternatives rejected

- **JPA everywhere.** `SKIP LOCKED`, `ON CONFLICT` and column-level privileges all work against the abstraction. A mapped journal entity could also be changed by accident through dirty checking.
- **SQL everywhere.** Defensible, since `Payment` needs only one locking read and one update. JPA was kept because it is the owner's main tool and its pitfalls are worth knowing.

## Consequences

Two styles of data access share a transaction, and the flush rule must be known. A test checks it.
