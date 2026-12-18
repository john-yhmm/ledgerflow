# Authorization matrix

Everything not listed is denied.

| Endpoint | Anonymous | Provider (signature) | Operator |
|---|---|---|---|
| `GET /actuator/health` | yes | yes | yes |
| `GET /actuator/prometheus` | no | no | yes |
| `POST /webhooks/{provider}` | no | yes | no |
| `POST /api/v1/payments` | no | no | yes, audited |
| `GET /api/v1/payments/{id}` | no | no | yes |
| `POST /api/v1/sellers` | no | no | yes, audited |
| `GET /api/v1/sellers/{id}` | no | no | yes |
| `POST /api/v1/orders` | no | no | yes, registers the order's payment in the same transaction, audited twice |
| `GET /api/v1/orders/{id}` | no | no | yes |
| `GET /api/v1/orders?orderReference=` | no | no | yes |
| `POST /api/v1/payments/{id}/capture-entry/correct` | no | no | yes, reason required, audited |
| `GET /api/v1/ledger/trial-balance` | no | no | yes |
| `GET /api/v1/ledger/payment-captures/{paymentId}` | no | no | yes |
| `GET /api/v1/provider-events` | no | no | yes |
| `POST /api/v1/provider-events/{id}/requeue` | no | no | yes, reason required, audited |
| `POST /api/v1/provider-events/{id}/accept` | no | no | yes, reason and repeated amount required, audited |
| `POST /api/v1/provider-events/{id}/close` | no | no | yes, reason required, the reported amount repeated if there is one, audited, cannot be undone |
| `GET /api/v1/outbox-events` | no | no | yes |
| `POST /api/v1/outbox-events/{id}/requeue` | no | no | yes, reason required, audited |

A reason is one line of at most 500 characters with at least one letter or digit. Control and format characters, such as zero-width spaces and characters that reverse the direction of text, are refused, so that a stored reason reads as it was written. A seller's name and an item's description follow the same rule, with at most 200 characters.

A request body to `/api/` is read only up to 256 KiB. A larger declared length is refused with 413 before anything is read; a body sent in chunks that grows past the limit is refused with 400. Without a password the answer is 401, whatever the size.

There are no lists of sellers or orders. An order is found by its id or by its reference.

There is one operator and one role. There is no way to edit a journal entry or to change the registered amount of a payment. An operator can capture a payment with an amount that the provider reported and that differs from the registered one, but cannot choose an amount freely. An operator can have a wrong capture entry reversed and posted again, but chooses neither accounts nor amounts. An operator can close a quarantined event; if it was the last open event about money in suspense, the suspense entry is reversed on that day. A closed event never changes again. An operator chooses which seller each item of an order belongs to, and nothing checks that choice: before payouts exist, sellers need a second approval and must be chosen by id, not by name. An order and its items cannot be changed or deleted by anyone through the API.

## Database roles

| Object | `ledgerflow_app` | `ledgerflow_owner` |
|---|---|---|
| `ledger.ledger_account` | read | owns |
| `ledger.journal_entry` | read, insert (not the posted time or the calculated columns) | owns; triggers still reject changes |
| `ledger.journal_line` | read, insert | owns; triggers still reject changes |
| `payments.payment` | read, insert, update of status, version, capture time and captured amount; a trigger refuses changes after the capture | owns |
| `payments.provider_event` | read, insert, update of processing columns; triggers refuse closing what is not quarantined, and any change to a closed event | owns |
| `payments.unmatched_capture` | read, insert, update of the release time, set when the money is matched or closed; a trigger allows that once | owns |
| `messaging.outbox_event` | read, insert, update of delivery columns | owns |
| `orders.seller` | read, insert | owns |
| `orders.customer_order` | read, insert (not the creation time) | owns; triggers refuse update, delete and truncate |
| `orders.order_item` | read, insert | owns; triggers refuse update, delete and truncate |
| `audit.operator_action` | insert | owns |

No role used by the application can delete from any table. `ApplicationPrivilegesIT` compares this table with what PostgreSQL really allows, column by column.
