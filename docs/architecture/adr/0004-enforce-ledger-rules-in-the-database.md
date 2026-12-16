# 0004. Enforce ledger rules in the database

Status: accepted, 2026-12-17

## Context

Java checks protect only the code path that contains them. A bug, a script or a second application can bypass them.

## Decision

A deferred constraint trigger checks at commit that debits and credits equal the entry total. Further triggers reject update, delete and truncate. The application role has no privilege to do so anyway. Posting ends with `SET CONSTRAINTS ... IMMEDIATE`, so an error appears inside the posting call; the commit remains the final check.

## Alternatives rejected

- **Validate in Java only.** Nothing would protect the data from any other writer.
- **One row per transfer, with a debit and a credit account.** Always balanced by construction, and a good design for high volume. Entries with several legs, such as fulfilment, become several linked rows, which is further from how accountants read a journal.
- **Signed amounts.** The check becomes `SUM = 0`. A side plus a positive amount reads like accounting and makes a sign error visible.

## Consequences

The trigger runs once per inserted row. For entries with a handful of lines that is acceptable; it has not been measured.
