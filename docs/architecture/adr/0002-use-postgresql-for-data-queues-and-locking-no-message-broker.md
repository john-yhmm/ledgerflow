# 0002. Use PostgreSQL for data, queues and locking; no message broker

Status: accepted, 2026-12-17

## Context

The system needs durable queues for the inbox and the outbox.

## Decision

Both queues are tables. Workers claim rows with `FOR UPDATE SKIP LOCKED`. PostgreSQL 18 is used because Flyway 12.11 is verified only up to that version.

## Alternatives rejected

- **Kafka or RabbitMQ.** There is one application, so nothing would consume from the broker. Writing to the database and a broker also recreates the dual-write problem that the outbox exists to solve, and consumers would still have to deduplicate.
- **PostgreSQL LISTEN/NOTIFY.** It wakes workers faster but does not store anything, so polling would still be needed.

## Consequences

Polling adds up to half a second of delay and a constant trickle of queries. A broker becomes reasonable when several independent consumers exist.
