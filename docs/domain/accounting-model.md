# Accounting model

**This is a simplification made for an engineering project. No accountant has reviewed it, and it claims no compliance with any standard.** Entry 1, its correction (7), the suspense account (8) and the closing of money in suspense (9) are implemented. The others are here to show that entry 1 leads somewhere sensible.

## Accounts

| Code | Account | Type | Seeded now |
|---|---|---|---|
| 1000 | Bank | Asset | |
| 1100 | Provider receivable | Asset | yes |
| 1300 | Input VAT | Asset | |
| 2100 | Order funds held pending fulfilment | Liability | yes |
| 2200 | Seller payable | Liability | |
| 2300 | Output VAT | Liability | |
| 2400 | Payouts in transit | Liability | |
| 2900 | Unmatched receipts (suspense) | Liability | yes |
| 4100 | Commission revenue | Revenue | |
| 5100 | Provider fees | Expense | |

Assets and expenses grow on the debit side. Liabilities and revenue grow on the credit side. The normal side follows from the type, so it is not stored.

Later work will also need accounts for settlement differences, refunds in transit, amounts owed by sellers, disputed funds and chargeback losses.

## Worked example

One order of THB 1,000.00. Commission 10%. VAT 7% on the commission. Provider fee 3.65% plus 7% VAT on the fee.

| # | Event | Debit | Credit | Why |
|---|---|---|---|---|
| **1** | **Capture** | **1100 1,000.00** | **2100 1,000.00** | The provider now owes us the money. We hold it for an order that is not fulfilled yet. |
| 2 | Fulfilment | 2100 1,000.00 | 2200 893.00, 4100 100.00, 2300 7.00 | The obligation splits: the seller's share, our commission, and VAT we owe the state. |
| 3 | Provider fee | 5100 36.50, 1300 2.56 | 1100 39.06 | The provider keeps its fee, so it owes us less. |
| 4 | Provider pays our bank | 1000 960.94 | 1100 960.94 | The receivable becomes cash and returns to zero. |
| 5a | Payout sent | 2200 893.00 | 2400 893.00 | We no longer owe the seller directly, but the bank has not confirmed. |
| 5b | Payout confirmed | 2400 893.00 | 1000 893.00 | The cash is gone. |
| 6 | Refund before fulfilment | 2100 1,000.00 | 1100 1,000.00 | Undoes entry 1. Revenue and VAT were never touched. |
| 7 | Correction | exact reversal of the wrong entry | | Then a new, correct entry. Posted rows are never edited. |
| 8 | Capture we cannot match | 1100 1,000.00 | 2900 1,000.00 | The provider owes us the money all the same, but nobody knows yet whom we hold it for. |

**Check after 1 to 5:** the bank holds 67.94. Our margin is 100.00 − 36.50 = 63.50, and we still owe 7.00 − 2.56 = 4.44 net VAT. 63.50 + 4.44 = 67.94.

## Why commission is not recorded at capture

The webhook proves one fact: 1,000.00 was captured. It does not say the order was delivered. Entry 1 records only what is known.

The strongest objection is: "If paying you settles the customer's debt, you owe the seller 893.00, not some undefined party 1,000.00." That may be true. The contract decides who the creditor is, and this project assumes it rather than having verified it. The account name says what is certain: we hold order funds until fulfilment. A seller's pending earnings can be shown from order data without posting them.

## Assumptions

| Assumption | Confidence |
|---|---|
| The marketplace is an agent, so only its commission is revenue (IFRS 15, B34 to B38) | Reasonable for a marketplace, but a judgement |
| The commission service is performed at fulfilment | Assumed |
| Output VAT on the commission arises at fulfilment | **Weak.** VAT on services generally arises on payment, or earlier if the tax invoice is issued or the service is used first ([Revenue Department](https://www.rd.go.th/english/37719.html)). Here the commission is taken out of funds we already hold. Needs a Thai accountant. |
| The marketplace is VAT-registered and reclaims input VAT | Assumed |
| One capture per payment. Its amount may differ from the registered one if an operator accepts that. | Design limit |
| Money we cannot match is a liability from the first day | Assumed |
| Money from suspense counts for its payment on the day it is released, also in a later month or year | Assumed. A question for an accountant, like the day of a correction. |
| Money in suspense that the provider does not owe us leaves by the reversal of its suspense entry, on the day an operator closes its last event. This also covers money the provider gave back to the customer. | Assumed. Whether a refund of unmatched money needs an entry of its own, and the day, are questions for an accountant. |
| A capture that was closed and comes back counts on the day it is posted | Assumed, for the same reason as a release |
| No withholding tax | Simplification |
| The books open on 1 January 2026 | Invented for this project. Earlier dates are refused as mistakes. |
| A correction counts on the day it is made, also when the mistake is from an earlier month or year | Assumed. Whether a material mistake may be handled this way is a question for an accountant. |
| A provider clock may be up to five minutes ahead of ours | Assumed. Around midnight, an event can then count on the next day. |

The 7% VAT rate is set by decree only until 30 September 2027 ([Forvis Mazars](https://www.forvismazars.com/th/en/insights/doing-business-in-thailand/tax/thailand-maintains-7-vat-rate-for-another-year), read on 2026-12-17), so any future calculation must read it from configuration.

## Orders and fulfilment

An order's total is fixed when it is created, and its payment expects exactly that amount (LF-013). An operator can still accept a capture of another amount for that payment. The books stay right, but 2100 then holds another amount than the order total. Decided by the owner on 2026-12-18: fulfilment (entry 2) handles only orders whose payment was captured at exactly the order total. Other orders stay visible and are settled through refunds.

## Money and rounding

- Amounts are whole satang in a 64-bit integer. No floating-point number ever holds money.
- An amount always travels with its currency. Adding two currencies is an error.
- Rates are basis points: 10% is 1,000.
- Each calculated component is rounded once, half up, to a satang.
- The seller receives the remainder: gross − commission − VAT. Entries we calculate therefore always balance.
- Figures calculated by the provider are booked as reported. If they differ from ours, the difference goes to a settlement-difference account, never into an adjusted amount.

VAT is calculated on the rounded commission. Rounding half up favours the platform on exact ties: at most half a satang for the commission and half for the VAT, so the seller can lose up to about one satang per order. Example: an order of THB 4.95 gives a commission of 49.5, rounded to 50 satang, and VAT of 3.5, rounded to 4. The seller gets 441 satang instead of 442.035.

The first milestone calculates nothing, so it contains no rounding code.

## Times and dates

- **Effective time** comes from the provider's event. An event without it, with one in the future, or with one before the books open is quarantined. Only its suspense entry then has the time of arrival, because an entry needs some time.
- **Accounting date** is the effective time as a calendar day in Bangkok. Corrections and releases from suspense are the exceptions, see below. 03:00 on 1 February in Bangkok is still 31 January in UTC; using UTC would put the payment in the wrong month.
- **Posted time** is set by the database.

Closing a period is not implemented. When it is, late events will count on the first open day, which is why the accounting date is stored and not calculated on read.

## Corrections

A wrong entry is reversed exactly and posted again. The entries of one business fact are numbered: 1 is the first posting, 2 reverses it, 3 is the new posting. [ADR 0012](../architecture/adr/0012-number-the-entries-of-a-fact.md) explains why.

- **A correction repairs a posting, never a fact.** The new entry is worked out from the payment. If the provider later reports another amount, that is a new event and not a correction.
- **Both new entries count on the day of the correction.** What was reported for a past day stays true. The new entry keeps the time of the capture as its effective time, and the reversal has the time of the correction.
- **Two exceptions:** a reversal never counts before the entry it reverses, and a posting never before its event. They matter when the wrong entry lies in the future, or around midnight.
- **A wrong accounting day alone cannot be corrected,** because the new entry would count today.
- The total debits and credits of an account grow with each correction and each release from suspense. Only the balance says how much money there is.

`source_id` is the smallest business fact: the payment whose capture is being recorded, or the unmatched capture. It is never the webhook.

## Money we cannot match

A capture that fits no payment is booked to 2900 in the transaction that quarantines its event: another amount than registered, a second charge, a payment nobody registered, a report without a believable time or a readable payment id. [ADR 0013](../architecture/adr/0013-book-unmatched-captures-to-suspense.md) explains the decision.

- **Once per capture, however many webhooks report it.** Reports mean the same capture if provider, payment id, time, amount and currency are equal. A missing time matches any time.
- **It leaves suspense when its capture is applied,** after a late registration or when an operator accepts the amount. The suspense entry is reversed and the capture posted, both on that day. On the day of the capture, 1100 would count twice for the days in between.
- **Or when nobody owes it to us.** An operator closes the event, because the provider never captured the money or gave it back. The suspense entry is reversed on the day of closing, with the last open event that reports the capture. [ADR 0014](../architecture/adr/0014-close-quarantined-events.md) explains the decision.
- **When in doubt, too much is in suspense.** While anything is on 2900, 1100 can be too high: a report with and one without a time may mean the same money.
- **The registered amount never changes.** The payment stores the captured amount beside it. That one is in the books and is told to the merchant.

These amounts are still **not** in the ledger:

| Case | Where it is visible |
|---|---|
| A capture in another currency | Quarantine list, `capturesNotInLedger`. There are only THB accounts. |
| A capture the database rejected (a bug), or whose booking failed every time | Quarantine list, `capturesNotInLedger` |
| A capture without a readable amount | Quarantine list, `unclear` |
| A refund or another type with an amount that we do not support | Quarantine list, `unclear`, because its direction is unknown |
| A capture whose payment is not registered yet | Nowhere for up to about 31 minutes, except in the age of the oldest waiting event; then in suspense |
| Two captures with the same amount **and** the same time | Nowhere. The contract has no capture id, so they look like one. Ask a real provider for one. |

## Closing money in suspense

THB 1,000.00 for a payment nobody registered, captured on 1 December. On 10 December the provider confirms that it was a test.

| Entry | Debit | Credit | Counts on |
|---|---|---|---|
| Unmatched capture | 1100 1,000.00 | 2900 1,000.00 | 1 December |
| Its reversal | 2900 1,000.00 | 1100 1,000.00 | 10 December |

- **Only money that nobody owes us is closed.** If the provider holds it or will pay it to us, it stays in suspense. LedgerFlow cannot check this; the operator says it in the reason.
- **With the last open event.** Closing a duplicate removes the event from the list, and the money stays as long as another open event reports the same capture. An event that has not been read yet does not count, because its content is unknown; it becomes a late report.
- **A late report is not booked again.** The list marks it `captureClosed` and counts it in no total. If its payment is captured after all, the entry counts on the day it is posted, because 1100 showed the money from 1 to 10 December already.
- **Money that was never booked,** such as dollars, leaves only the list. Closed events are not in the API; the runbook has a query.

