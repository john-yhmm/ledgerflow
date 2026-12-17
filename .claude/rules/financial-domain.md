---
paths:
  - "backend/src/**/ledger/**"
  - "backend/src/**/payments/**"
  - "backend/src/**/shared/Money*"
  - "backend/db/migration/**"
  - "docs/domain/**"
---

# Financial domain

- Read `docs/domain/accounting-model.md` before touching a posting. It is the source for accounts and entries.
- Only `ledger` knows account codes. Other modules say what happened, not which accounts move.
- An entry is debits equal to credits equal to its total, per currency, above zero.
- One business fact has one current entry, held by the unique key (`posting_type`, `source_id`, `revision`) and the foreign key to the previous revision. First postings are revision 1. Hitting that key is a bug to alert on, not a duplicate to ignore.
- Post only what is proven. A capture webhook proves the captured amount, so commission, VAT and provider fees are not posted at capture.
- Corrections are an exact reversal plus a new entry in one transaction, worked out from the fact and never from operator input. They count on the day they are made.
- The `accounting_date` of a first posting is the day in Asia/Bangkok of the time the event happened, not of the time we processed it.
- Money must never disappear quietly. If a capture cannot be posted, quarantine it and show its amount.
- A payment only moves to a higher state rank. A new event type must keep the result independent of arrival order, and the permutation test must cover it.
- Round each calculated part once, half up; the remainder goes to the seller. Rates are basis points from configuration.
- Do not invent accounting or tax rules. Mark them as assumptions in the accounting model.
