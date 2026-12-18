# Authorization matrix

Everything not listed is denied.

| Endpoint | Anonymous | Provider (signature) | Operator |
|---|---|---|---|
| `GET /actuator/health` | yes | yes | yes |
| `GET /actuator/prometheus` | no | no | yes |
| `POST /webhooks/{provider}` | no | yes | no |
| `POST /api/v1/payments` | no | no | yes, audited |
| `GET /api/v1/payments/{id}` | no | no | yes |
| `POST /api/v1/payments/{id}/capture-entry/correct` | no | no | yes, reason required, audited |
| `GET /api/v1/ledger/trial-balance` | no | no | yes |
| `GET /api/v1/ledger/payment-captures/{paymentId}` | no | no | yes |
| `GET /api/v1/provider-events` | no | no | yes |
| `POST /api/v1/provider-events/{id}/requeue` | no | no | yes, reason required, audited |
| `POST /api/v1/provider-events/{id}/accept` | no | no | yes, reason and repeated amount required, audited |
| `POST /api/v1/provider-events/{id}/close` | no | no | yes, reason required, the reported amount repeated if there is one, audited, cannot be undone |
| `GET /api/v1/outbox-events` | no | no | yes |
| `POST /api/v1/outbox-events/{id}/requeue` | no | no | yes, reason required, audited |

A reason is one line of at most 500 characters with at least one letter or digit. Control and format characters, such as zero-width spaces and characters that reverse the direction of text, are refused, so that a stored reason reads as it was written.

There is one operator and one role. There is no way to edit a journal entry or to change the registered amount of a payment. An operator can capture a payment with an amount that the provider reported and that differs from the registered one, but cannot choose an amount freely. An operator can have a wrong capture entry reversed and posted again, but chooses neither accounts nor amounts. An operator can close a quarantined event; if it was the last open event about money in suspense, the suspense entry is reversed on that day. A closed event never changes again.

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
| `audit.operator_action` | insert | owns |

No role used by the application can delete from any table. `ApplicationPrivilegesIT` compares this table with what PostgreSQL really allows, column by column.
