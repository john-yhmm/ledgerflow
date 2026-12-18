# Glossary

| Term | Meaning here |
|---|---|
| Marketplace | The platform itself. It arranges sales between customers and sellers and earns a commission. |
| Seller | A business that sells through the marketplace. Registered by the operator with a name; cannot log in yet. |
| Order | What a customer bought: items from one or more sellers, and one payment for the total. Never changes once created. |
| Order reference | The merchant's name for an order. Unique among orders. A payment registered on its own may share it, so the payment id is what identifies a payment. |
| Payment | What the marketplace expects to receive for one order, and what has become of it. Created with its order, or registered on its own. |
| Provider | The external company that takes the customer's money. Simulated. |
| Authorize | The provider confirms the customer can pay. No money has moved. |
| Capture | The provider has taken the money. It now owes that money to the marketplace. |
| Webhook | An HTTP request the provider sends to report an event. |
| Webhook id | The provider's identifier for one message. It stays the same when that message is sent again. |
| Provider event | A webhook as we stored it: the exact bytes, its signature, and what we did with it. |
| Inbox | The table of provider events. Work is taken from it after the webhook has been acknowledged. |
| Outbox | The table of events we must tell others about, written in the same transaction as the change they describe. |
| Claim | Taking one row to work on, by counting an attempt and moving its next attempt into the future. |
| Quarantined | An inbox event the system will not retry by itself. An operator must look at it. |
| Dead | An outbox event that has used all its delivery attempts. |
| Requeue | An operator's decision to let a quarantined or dead row be tried again. |
| Close | An operator's decision that a quarantined event will never be processed. Its money leaves suspense with the last open event about it. |
| Satang | The minor unit of the Thai baht. 100 satang = THB 1.00. All amounts are stored in satang. |
| Journal entry | One financial event, recorded as two or more lines whose debits equal their credits. |
| Posting | Writing a journal entry. A posted entry never changes. |
| Suspense | Account 2900, for money we hold without knowing for whom. |
| Unmatched capture | A capture the provider reported and that fits no payment we know. Its money is in suspense. |
| Release | Moving money from suspense to its payment, once that is known. |
| Accept | An operator's decision that a capture belongs to its payment although the amount differs. |
| Reversal | An entry with the same lines as an earlier one and the sides exchanged. Together they move nothing. Used for corrections and releases. |
| Revision | The position of an entry in the history of one fact: 1 posting, 2 its reversal, 3 the new posting. |
| Effective time | When the money event happened, according to the provider. For a reversal, when it was made. For money in suspense without a believable time, when we heard about it. |
| Posted time | When we wrote the entry, according to the database clock. |
| Accounting date | The calendar day in Bangkok on which the entry counts. For a correction or a release, the day it is made. |
| Trial balance | Total debits and credits per account. The two grand totals must be equal. |
| Correlation id | An id we create for each stored webhook, and for each correction, and copy to everything it causes. |
