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
| `GET /api/v1/outbox-events` | no | no | yes |
| `POST /api/v1/outbox-events/{id}/requeue` | no | no | yes, reason required, audited |

There is one operator and one role. There is no way to edit a journal entry, change a payment's amount or set a payment's state through the API. An operator can have a wrong capture entry reversed and posted again, but chooses neither accounts nor amounts.

## Database roles

| Object | `ledgerflow_app` | `ledgerflow_owner` |
|---|---|---|
| `ledger.ledger_account` | read | owns |
| `ledger.journal_entry` | read, insert (not the posted time or the calculated columns) | owns; triggers still reject changes |
| `ledger.journal_line` | read, insert | owns; triggers still reject changes |
| `payments.payment` | read, insert, update of status, version and capture time | owns |
| `payments.provider_event` | read, insert, update of processing columns | owns |
| `messaging.outbox_event` | read, insert, update of delivery columns | owns |
| `audit.operator_action` | insert | owns |

No role used by the application can delete from any table. `ApplicationPrivilegesIT` compares this table with what PostgreSQL really allows, column by column.
