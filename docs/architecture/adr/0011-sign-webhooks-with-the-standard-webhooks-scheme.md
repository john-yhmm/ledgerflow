# 0011. Sign webhooks with the Standard Webhooks scheme

Status: accepted, 2026-12-17

## Context

The webhook endpoint is public by nature. Anyone can send a request to it.

## Decision

HMAC-SHA256 over `id.timestamp.body`, with a five-minute tolerance and a list of active secrets. Outgoing notifications use the same scheme with a different secret.

## Alternatives rejected

- **A scheme of our own.** No benefit, and every home-made detail is a chance for a mistake.
- **Asymmetric signatures.** Better when many receivers share one sender, because a receiver's leaked key cannot forge messages. With one sender and one receiver it only adds key handling.
- **An API key in a header.** Does not protect the body and can be replayed forever.

## Consequences

Both sides hold the same secret, so whoever leaks it enables forgery. The secret must be rotated by adding a second one before removing the first.
