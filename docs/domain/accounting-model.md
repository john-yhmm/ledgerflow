# Accounting model

**This is a simplification made for an engineering project. No accountant has reviewed it, and it claims no compliance with any standard.** Only entry 1 is implemented. The others are here to show that entry 1 leads somewhere sensible.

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
| 2900 | Unmatched receipts (suspense) | Liability | |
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

**Check after 1 to 5:** the bank holds 67.94. Our margin is 100.00 − 36.50 = 63.50, and we still owe 7.00 − 2.56 = 4.44 net VAT. 63.50 + 4.44 = 67.94.

## Why commission is not recorded at capture

The webhook proves one fact: 1,000.00 was captured. It does not say the order was delivered. Entry 1 records only what is known.

The strongest objection is: "If paying you settles the customer's debt, you owe the seller 893.00, not some undefined party 1,000.00." That may be true. The contract decides who the creditor is, and this project assumes it rather than having verified it. The account name says what is certain: we hold order funds until fulfilment. A seller's pending earnings can be shown from order data without posting them.

## Assumptions

| Assumption | Confidence |
|---|---|
| The marketplace is an agent, so only its commission is revenue (IFRS 15, B34 to B38) | Reasonable for a marketplace, but a judgement |
| The commission service is performed at fulfilment | Assumed |
| Output VAT on the commission arises at fulfilment | **Weak.** VAT on services generally arises on payment, and funds are withheld earlier. Needs a Thai accountant. |
| The marketplace is VAT-registered and reclaims input VAT | Assumed |
| One full capture per payment | Design limit of this milestone |
| No withholding tax | Simplification |

The 7% VAT rate is set by decree only until 30 September 2027, so any future calculation must read it from configuration.

## Money and rounding

- Amounts are whole satang in a 64-bit integer. No floating-point number ever holds money.
- An amount always travels with its currency. Adding two currencies is an error.
- Rates are basis points: 10% is 1,000.
- Each calculated component is rounded once, half up, to a satang.
- The seller receives the remainder: gross − commission − VAT. Entries we calculate therefore always balance.
- Figures calculated by the provider are booked as reported. If they differ from ours, the difference goes to a settlement-difference account, never into an adjusted amount.

Rounding half up favours the platform on exact ties. The bias is below one satang per order and is stated here rather than hidden.

The first milestone calculates nothing, so it contains no rounding code.

## Times and dates

- **Effective time** comes from the provider's event, never from the time of delivery. An event without it, or with one in the future, is quarantined.
- **Accounting date** is the effective time as a calendar day in Bangkok. 03:00 on 1 February in Bangkok is still 31 January in UTC; using UTC would put the payment in the wrong month.
- **Posted time** is set by the database.

Closing a period is not implemented. When it is, late events will count on the first open day, which is why the accounting date is stored and not calculated on read.

## Corrections later

`UNIQUE (posting_type, source_id)` allows one capture entry per payment. Reversing and re-posting will need a revision number in that key. It can be added by a migration without touching posted rows, because revision 1 is true for every existing entry. What could not be repaired later is a wrong `source_id`, so its meaning is fixed now: the smallest business fact, here the payment whose capture is being recorded. It is never the webhook.

## Money we know about but have not posted

A capture whose amount differs from the registered amount is quarantined and **not** in the ledger, although the provider really holds that money. The trial balance still balances, so it cannot reveal the gap. The operator endpoint for quarantined events shows their total for this reason. Posting them to 2900 must come before provider settlement is built; otherwise entry 4 would credit 1100 with money that was never debited.
