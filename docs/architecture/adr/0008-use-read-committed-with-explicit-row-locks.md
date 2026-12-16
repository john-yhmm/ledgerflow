# 0008. Use READ COMMITTED with explicit row locks

Status: accepted, 2026-12-17

## Context

Two workers may handle events for the same payment at once.

## Decision

Transactions run at PostgreSQL's default level. Processing locks the event row and then the payment row, always in that order. Unique constraints back this up.

## Alternatives rejected

- **SERIALIZABLE with retries.** Safer by default, because nobody has to spot the conflict. Every transaction must then be able to run again after a serialization failure. Here each rule depends on one row that can be locked, so a lock is simpler and easier to explain.

## Consequences

This does not carry over to payouts. Two payouts can each read a sufficient balance and together overdraw it, because the balance is a sum and not a row. That feature must lock a row per seller or use SERIALIZABLE.
