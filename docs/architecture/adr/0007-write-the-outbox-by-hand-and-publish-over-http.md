# 0007. Write the outbox by hand and publish over HTTP

Status: accepted, 2026-12-17

## Context

The merchant must learn about a capture, and the message must not be lost or invented.

## Decision

The event is inserted in the capture's transaction. A relay claims it, sends a signed HTTP request, and marks it published. Delivery is at least once; the event id is the receiver's deduplication key.

## Alternatives rejected

- **Spring Modulith's event publication registry.** A good production choice, with resubmission built in. This project exists partly to understand the mechanism, and hiding it would defeat that.
- **Send the request right after the commit.** Lost if the process dies in between.
- **A listener in the same application as the only consumer.** It shares the database, so the problem an outbox solves could not occur and nothing would be demonstrated.
- **Change data capture.** Adds Kafka Connect or similar to operate.

## Consequences

The relay, its retries and its tests are ours to maintain.
