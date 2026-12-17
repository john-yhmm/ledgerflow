# 0003. Receiving webhooks

2026-12-17. Feature LF-004. Status: implemented and tested. What the events say is handled by LF-005.

## Problem

Business: anyone on the internet can send a request that says "this payment was captured". And if we answer 200 but lose the message, the provider never sends it again.

Engineering: prove where the message came from before doing anything with it, and make the 200 mean something exact.

## Design

1. Read at most 64 KB and one byte. One byte too many is a 413, without ever holding a huge body in memory.
2. Check the format of three headers. Each must appear exactly once.
3. Check the timestamp (five minutes) and the HMAC-SHA256 signature over the raw bytes.
4. Insert the row. Only then answer 200.

The JSON is not parsed at this point. A 200 means: these exact bytes are committed.

Three details:

- **The type system helps.** `Inbox.store` accepts only a `VerifiedWebhook`, and only the verifier can create one. Forgetting the check does not compile.
- **PostgreSQL calculates the body hash** (generated column). It is part of the unique key, so the application cannot get it wrong.
- **The answer does not say why** a webhook was refused. The log does.

## Alternatives rejected

| Alternative | Why not |
|---|---|
| Parse first, then verify | Runs a parser on bytes from strangers. Also, writing the JSON out again changes the bytes, and the signature no longer matches. |
| Key on the webhook id alone | If a provider reuses an id for other content, the second message gets a 200 and vanishes |
| Remember ids in memory or in a cache | Lost at a restart, and not shared between instances |
| Answer 500 for everything that fails | Forged messages would be sent again and again. 503 says "try again", 401 says "do not". |

## Evidence

Each check was removed or broken in a copy of the code, and all 245 tests were run.

| Removed or broken | Tests that failed |
|---|---|
| Signature check | 12 |
| Timestamp check | 3 |
| Timestamp check for the future only | 1 |
| Headers exactly once | 3 |
| Id in the signed text | 15 |
| Secrets separated by provider | 1 |
| Refusal of a secret shared by two providers | 1 |
| Body hash in the unique key | 1 |
| Unique key | 2 |
| Size limit | 1 |
| 503 when the row could not be stored | 1 |
| Column limits that protect the stored evidence | 3 |

The signature code is checked against the example published with the Standard Webhooks scheme. `openssl dgst -sha256 -mac HMAC` gives the same value for that example, so the reference does not depend on this code. The tests sign with their own code and not with the application's.

The test for two identical webhooks at the same moment makes both requests wait for one uncommitted row, checks in `pg_stat_activity` that both really wait, and then releases them.

## Limits

- Whoever holds the secret can forge webhooks.
- A slow sender can keep a connection open. That needs a proxy or a read timeout in front, before the application leaves the local machine.
- Within five minutes the same webhook can be replayed. It is deduplicated, so this has no effect, but it is accepted.

## In an interview

"I verify the raw bytes before parsing, and I store before I acknowledge. A 200 means the bytes are committed, not that the event was processed. If the database is down I answer 503, because the provider will then send it again. If I answered 200 first, a crash in between would lose a payment."
