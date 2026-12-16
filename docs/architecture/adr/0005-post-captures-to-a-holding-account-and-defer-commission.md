# 0005. Post captures to a holding account and defer commission

Status: accepted, 2026-12-17

## Context

At capture we know that money was taken. We do not know that the order was delivered.

## Decision

A capture debits 1100 and credits 2100 for the full amount. Commission, VAT and the seller's share are recorded at fulfilment.

## Alternatives rejected

- **Split into seller share and commission at capture.** The seller's balance is visible sooner, but every refund before delivery must reverse revenue and VAT, and the webhook would be used as evidence for something it does not say.

## Consequences

Seller balances cannot be read from the ledger until fulfilment exists. See the [accounting model](../../domain/accounting-model.md) for the assumptions.
