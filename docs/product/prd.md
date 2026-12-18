# Product requirements

Status of each requirement: [feature-list.json](../../feature-list.json).

## Problem

A marketplace collects money from customers on behalf of sellers. The payment provider tells it what happened through webhooks, and those webhooks can arrive twice, late, out of order, or not at all. The platform's own processes can die between any two statements. If either causes a payment to be recorded twice or not at all, the books are wrong and somebody loses money.

LedgerFlow is a simulation built to study and demonstrate that problem. It uses synthetic data only.

## Users

| User | Needs |
|---|---|
| Operator | Register sellers and orders, see what happened to a payment, find money that could not be processed, retry it or accept another amount with a recorded reason |
| Payment provider (simulated) | A webhook endpoint that acknowledges only what it has stored |
| Merchant system (simulated) | A signed notification when a payment is captured |

## First milestone: payment capture

| ID | Requirement |
|---|---|
| F1 | An operator can register an expected payment: order reference, provider payment id, amount, currency |
| F2 | The system accepts signed provider webhooks and rejects unsigned, altered or stale ones without storing them |
| F3 | A webhook is acknowledged only after its exact bytes are durably stored |
| F4 | Repeated, reordered and concurrent webhooks lead to the same payment state and the same ledger |
| F5 | A capture updates the payment, posts one balanced journal entry and creates one outbox event, atomically |
| F6 | A captured payment leads to a signed notification to the merchant URL, delivered at least once |
| F7 | Events that cannot be processed are visible with their amounts, and an operator can requeue them with a reason. This includes second captures, and types we do not support if they carry an amount. |
| F8 | An operator can read a trial balance calculated from the journal |

## After the first milestone

| ID | Requirement |
|---|---|
| F9 | An operator can have a wrong capture entry reversed and posted again, with a reason, and can read the whole history of the entry |
| F10 | Captured money that cannot be matched is in the books at once, on a suspense account, and moves to its payment when it is matched |
| F11 | An operator can accept a capture whose amount differs from the registered one, with a reason. The registered amount stays as it was. |
| F12 | An operator can close a quarantined event that will never be processed, with a reason. Its money leaves suspense once no open event reports it. |
| F13 | An operator can register sellers and create an order with items from several sellers. Creating the order registers one expected payment for its total. Orders never change. |

## Non-functional requirements

| ID | Requirement | How it is checked |
|---|---|---|
| N1 | No financial effect is duplicated or lost when the process is killed at any point | Process-kill and commit-failure tests |
| N2 | Posted journal rows cannot be changed or deleted by the application | Tests as the application role and as the owner role |
| N3 | One correlation id links webhook, journal entry, outbox event and log lines | Integration test |
| N4 | Secrets never appear in the repository or in logs | Review, ignore rules, log policy |
| N5 | A partial verification run cannot be mistaken for a full one | `scripts/verify.sh` output and exit codes |

There is no performance requirement yet. No throughput or latency number may be claimed until one has been measured and the method written down.

## Not in the first milestone

Orders and sellers (now F13), commission, settlement, payouts, refunds, partial captures, calls from LedgerFlow to the provider, reconciliation, real user accounts, tenant isolation, rate limiting, OpenAPI, tracing, load tests, a frontend, and anything involving AI.

## Never in scope

Real money, real card data, production bank or provider accounts, and claims of accounting or regulatory compliance.
