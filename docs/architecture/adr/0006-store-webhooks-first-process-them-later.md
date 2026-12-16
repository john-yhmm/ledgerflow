# 0006. Store webhooks first, process them later

Status: accepted, 2026-12-17

## Context

The provider waits a few seconds for an answer and retries on its own schedule.

## Decision

The endpoint verifies the signature, stores the raw bytes and answers 200. A worker claims the event in one short transaction and processes it in another.

## Alternatives rejected

- **Process inside the request, in one transaction.** Simpler, and it needs no worker. But retries then depend on the provider's schedule, and one faulty event produces errors at the provider until it gives up.
- **Hold the row lock from claim to commit, without a separate claim.** One commit less. But an event that kills the process is never counted, and is tried again forever.

## Consequences

The payment is updated a moment after the 200. Each event costs one extra commit.
