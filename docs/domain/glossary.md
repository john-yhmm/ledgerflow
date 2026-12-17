# Glossary

| Term | Meaning here |
|---|---|
| Marketplace | The platform itself. It arranges sales between customers and sellers and earns a commission. |
| Seller | A business that sells through the marketplace. Not modelled yet. |
| Payment | What the marketplace expects to receive for one order, and what has become of it. |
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
| Satang | The minor unit of the Thai baht. 100 satang = THB 1.00. All amounts are stored in satang. |
| Journal entry | One financial event, recorded as two or more lines whose debits equal their credits. |
| Posting | Writing a journal entry. A posted entry never changes. |
| Reversal | An entry with the same lines as a wrong one and the sides exchanged. Together they move nothing. |
| Revision | The position of an entry in the history of one fact: 1 posting, 2 its reversal, 3 the new posting. |
| Effective time | When the money event happened, according to the provider. For a reversal, when the correction was made. |
| Posted time | When we wrote the entry, according to the database clock. |
| Accounting date | The calendar day in Bangkok on which the entry counts. For a correction, the day it is made. |
| Trial balance | Total debits and credits per account. The two grand totals must be equal. |
| Correlation id | An id we create for each stored webhook, and for each correction, and copy to everything it causes. |
