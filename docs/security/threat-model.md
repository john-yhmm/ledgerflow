# Threat model

LedgerFlow runs on a developer's machine with synthetic data. This document separates what is protected now from what a production system would also need.

## Trust boundaries

```mermaid
flowchart LR
    subgraph Untrusted
      P[Anyone who can reach the webhook endpoint]
      M[Merchant endpoint]
    end
    subgraph Application
      W[Webhook verification] --> A[Modules]
      O[Operator API] --> A
    end
    subgraph Database
      R[ledgerflow_app privileges] --> T[(Tables and triggers)]
    end
    P -->|signature| W
    Op[Operator] -->|password| O
    A -->|limited role| R
    A -->|signed| M
```

| Boundary | Checked by |
|---|---|
| Internet to webhook endpoint | Signature, timestamp, size and content type, before anything is stored |
| Operator to API | Password; everything not listed is denied |
| Application to database | A role that cannot change posted entries |
| Application to merchant | The URL comes from configuration, never from a request |

## Threats

| Threat | Control | What remains |
|---|---|---|
| Forged or altered webhook | HMAC over the raw bytes, compared in constant time | Anyone holding the secret can forge. A forged capture creates entries on 1100 and 2900 without a registered payment. An operator can close it, which reverses the suspense entry. A closed forgery with the payment id, amount and time of a real capture, or without a time, makes the later real report a late one: not booked, or counting on the day it is posted. It reaches 2100 only with a payment of that amount, or if an operator accepts it. |
| Flood of signed captures | One entry per capture; the list reads them through indexes | The suspense account and the list fill up. No limit per provider. |
| Replayed webhook | Five-minute window, then the inbox key | None known |
| Header tricks (repeated or malformed headers) | Each header exactly once, in a strict format | |
| Our own notification sent back to us as a provider webhook | Separate secrets for the two directions | Nothing checks that they differ; `init.sh` generates them separately |
| One provider's message sent to another provider's path | Each provider has its own secrets; sharing one stops start-up | |
| Very large body | JSON only; at most 64 KB is read; file uploads are switched off | Slow clients can hold connections. Needs a proxy. |
| Wrong amount through lenient parsing | Decimals, strings and duplicate keys are rejected | |
| Wrong amount through a wrong unit | Comparison with the registered amount. An operator can accept another one: the list shows both, the amount has to be repeated, reason and audit row. | The same mistake on both sides. An operator who accepts a wrong or forged amount: there is no second approval and no way back. |
| Application tricked into calling another address | The merchant URL comes from the configuration only; redirects are not followed | Whoever controls the configuration |
| Merchant that answers slowly or without end | Time limits for connecting and for the whole answer; the content is not used | One slow merchant delays its own notifications |
| Posted entries changed | Role privileges and triggers | The owner role can still do it. On a developer's machine its password is in `.env`, which the application's own OS user can read. A compromised application could therefore find it. A real deployment must keep that password elsewhere. |
| Balanced but false entry posted by a compromised application | None | Only reconciliation with the provider would find it. It could also reverse a real entry, mark money as released, or capture a payment with a false amount, without an audit row. |
| Closing used to take money out of the books | The event must be quarantined; the amount is repeated; reason and audit row in the same transaction; the money leaves only with the last open event about it; triggers keep a closed event unchanged | No second approval and no way back. A resend of the same delivery is dropped as a duplicate, so a real capture closed by mistake comes back only with a new delivery id or through reconciliation. The audit row does not say whether money moved; the reversal has the event's correlation id. |
| Correction used to change the books | The entry is worked out from the payment; a correct entry is refused; reason and audit row in the same transaction | The running release decides what is correct. A faulty one can replace a right entry with a wrong one. |
| Stolen or guessed operator password | Generated, used only on the local machine | No lockout, no rate limit. The password is enough to close every quarantined event and so to empty suspense for good. Each wrong password costs a BCrypt calculation, and each call of the public health endpoint a database connection. |
| A reason that looks empty, or reads differently than it is stored | One rule for every operator endpoint (`ReasonText`): a letter or digit is required; control, format and line-separator characters are refused | The database checks only that a reason is not blank. Meaningless text such as "x" is still accepted. |
| Order whose items, total and payment disagree, or that takes over another payment | Deferred trigger: total equals the items, payment expects that total, currency and reference, and was PENDING when the order was stored; one order per payment and per reference; orders and items never change | The owner role can drop the triggers. A payment registered on its own can still be captured and is not tied to any order. |
| One order reference on several payments | Unique among orders | `POST /api/v1/payments` can still register other payments with the same reference. The merchant must rely on the payment id. |
| Item attributed to the wrong seller, or to a seller whose name looks like another's | Names follow the text rule: format and control characters are refused; sellers are chosen by id | Letters from another script that look alike, such as a Cyrillic "а", are accepted. Nothing checks the operator's choice of seller. Before payouts: second approval, and seller identity beyond a name (LF-019). |
| Order payment captured at another amount than the order total | An operator must accept the amount, as for any payment | The books stay right. Decided on 2026-12-18: fulfilment (LF-014) handles only orders whose payment was captured at exactly the total. |
| Very large operator request, for example an order with a million items | 256 KiB per body, checked before Spring reads it; declared length refused with 413, a chunked body stops at the limit | Slow clients, as for webhooks |
| Cross-site request with the browser's stored password | The API accepts only JSON, which a foreign page cannot send without permission | |
| Secrets in the public repository | `.env` is ignored; `.env.example` has empty values; GitHub's secret scanning and push protection are on | Human error. Our own webhook secrets share the prefix `whsec_` with Stripe, so GitHub reports them as Stripe keys. |
| Secrets or payloads in logs | Logs carry codes and ids; database error details are switched off | |

## Deferred, and why

| Item | When |
|---|---|
| Accounts, roles, per-object authorization, tenant isolation | With seller logins (LF-019). Sellers exist since LF-013, but cannot log in, so one operator still has nothing to be isolated from. |
| Two-person approval for requeue, corrections, accepted amounts, closing and payouts | With payouts |
| Rate limiting, TLS, protection from slow clients | Before any exposure beyond the local machine, at a proxy |
| Reconciliation | After settlement |
| Secrets manager, encryption of stored payloads | Before real data, which is out of scope |

## Limits on AI

No AI component exists in the application. If one is added, it must not approve payouts, issue refunds, post entries or hold database credentials.

Claude Code works on this repository. Its settings ask before a push and deny reading `.env`. These prevent accidents. They are not a security boundary: the same command written differently is not matched. Keep nothing valuable in `.env`.

## Security tests

Signature, timestamp and header failures; oversized bodies; decimals and duplicate keys in amounts; access without a password; unknown paths; privileges of the application role; reversals that are no mirror; changes to what was captured; closing without a password, without a quarantine or without the repeated amount; changes to a closed event; reasons that look empty; seller names and descriptions with control, format and lone surrogate characters; orders that do not add up or take over another payment, also through direct SQL as the application and as the owner; request bodies over the size limit, declared and chunked; refusal to start with excessive privileges.
