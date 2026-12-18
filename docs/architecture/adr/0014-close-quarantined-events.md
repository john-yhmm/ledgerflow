# 0014. Let an operator close a quarantined event, and its money with the last one

Status: accepted, 2026-12-18. Changes [0013](0013-book-unmatched-captures-to-suspense.md), where money that belongs to no payment stayed in suspense, and corrects the last sentence of [0012](0012-number-the-entries-of-a-fact.md).

## Context

Some quarantined events will never be processed: a refund we cannot book, an unreadable body, a test capture nobody registered, a second charge that the provider has given back. They stayed in the operator's list for ever, and their money stayed on account 2900. A list that never empties is not read, and a suspense balance that never goes down says nothing.

## Decision

`POST /api/v1/provider-events/{id}/close` with a reason, and with the reported amount repeated if the event reports one.

- **Closing means: the provider does not owe us this money.** It was never captured, or it was given back. The suspense entry is reversed exactly, on the day of closing. Until then the books said what we had been told.
- **The money leaves with the last open event about the capture.** Several webhooks may report one capture. Closing a duplicate only ends that event. Open means QUARANTINED or RECEIVED, and the event must have been read: what an unread event reports is not known yet.
- **The decision comes after the advisory lock** on provider and payment id. Otherwise two operators who close the last two events at once would each see the other one as open.
- **A closed event is final.** Status `CLOSED`, a status of its own because a person decided it and not the program. It keeps the reason and the time of its quarantine. Triggers refuse any change to it, and closing anything that is not quarantined.
- **A late report of a closed capture is not booked again.** The list marks it `captureClosed` and counts it in no total. If its payment is registered or its amount accepted after all, the capture counts on the day it is posted, like a capture released from suspense.

The last sentence of 0012 says that the application never writes a history that ends with a reversal. That has not been true since the release from suspense in LF-012, and closing does it too: the history of an unmatched capture ends with its reversal.

## Alternatives rejected

- **IGNORED instead of a new status.** Would mix decisions of the program with decisions of a person.
- **Closing one event closes all events about the capture.** One click would end events the operator has not seen.
- **A new posting type for money that was given back.** Same accounts and amounts as the reversal. The reason is in the audit row, and reversals are already checked by the database.
- **Book the money again when a late webhook reports it.** A late duplicate would undo the operator's decision.
- **Refuse to close while money is in suspense.** Second charges that were given back would stay there for ever.
- **Count every unread event of the provider as open.** If it turns out to be about another payment, the money stays in suspense with no event that asks about it.
- **Reopen a closed event.** Needs a third entry and its own rules.

## Consequences

- A wrong closing cannot be undone. The repeated amount and the audit row are the only protection. If the payment can still be registered and the provider reports the capture again, it comes back as a late report.
- Whether the money really went back is for the operator to know. LedgerFlow cannot check it, and reconciliation (LF-017) does not exist yet.
- Closed events are not in the API. The runbook has a database query for them.
- The day of a capture after a closing is set by the application, not checked by the database.
- A partial index on open events (`V18`) keeps a closing fast, however many webhooks the inbox holds.
