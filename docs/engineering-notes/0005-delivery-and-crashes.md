# 0005. Telling the merchant, and surviving a crash

2026-12-17. Features LF-007 to LF-010. Status: implemented and tested.

## Problem

Business: the merchant must learn about every capture. A notification that is lost means goods that are never sent.

Engineering: a database commit and an HTTP call cannot be one transaction. Whatever the order, the process can die between them.

## Design

The capture writes an outbox row in its own transaction. A relay sends it afterwards: claim (commit), send, mark as published (commit).

| If the process dies | Result |
|---|---|
| before the claim | The row is still due |
| after the claim, before sending | Due again after 90 seconds |
| after the merchant accepted, before the mark | **Sent again with the same id**. After the last of 15 attempts it ends as DEAD, although the merchant has it. |

The last row cannot be avoided. The sender can choose between "maybe twice" and "maybe never", and here it is "maybe twice". The merchant recognises the id.

Details that matter:

- **No transaction while waiting.** Otherwise a slow merchant holds our connections and locks.
- **Only 2xx is a yes.** Redirects are not followed: they would carry a signed notification to an address nobody configured.
- **The timeout covers the whole answer.** A server that answers 200 and then sends bytes forever would otherwise stop the relay for good.
- **A late success counts, a late failure does not.** Whichever attempt it was, the merchant has the notification, even if the event was given up in the meantime. But an old failure must not disturb a newer attempt.

## Alternatives rejected

| Alternative | Why not |
|---|---|
| Send inside the processing transaction | If the commit then fails, the merchant was told about a capture that does not exist |
| Send right after the commit, without an outbox | If the process dies in between, nobody remembers |
| Spring Modulith's event registry | A good choice for production. Here the mechanism itself is what should be understood. |

## The kill tests

`CrashRecoveryIT` starts the packaged application as its own process and kills it with `SIGKILL`: no shutdown hook, no `finally`, no rollback sent.

1. **Inside the processing transaction.** A table lock stops the transaction at its last insert. By then the payment is changed and the entry is written, but not committed. After the kill, nothing of that is visible, and the attempt is counted. After a restart there is one entry and one notification.
2. **After the merchant received the notification.** The simulated merchant takes the notification and does not answer. After a restart it arrives again, with the same id and the same bytes.

## Evidence

Each mechanism was removed or broken in a copy of the code.

| Removed or broken | Tests that failed |
|---|---|
| Only 2xx counts as delivered | 8 |
| Redirects not followed | 1 |
| Time limit for the answer | 2 |
| Same id for every attempt | 6 |
| Timestamp in the signed text | 1 |
| No transaction while sending | 2 |
| Attempt check in failure reports | 1 |
| Limit for events that never report back | 1 |
| Retries | 10 |
| Marking only after sending | 11, including the kill test |
| Claim separate from the work | 1 (kill test) |
| Ledger entry in the same transaction | 1 (kill test) |
| No amounts in the log | 1 |
| Correlation id while processing | 1 |

The first time the time limit was removed, the test did not fail. It hung forever. It now has a limit of its own.

## Something monitoring would have missed

A counter did not exist until the first event of its kind. The first rejected webhook would then have appeared as a new number and not as an increase, and an alert on the increase would have stayed silent. All results are now registered with 0 at the start. A test found this by asking for the value before anything had happened.

## Limits

- The claim of a dead process expires after 60 seconds (inbox) or 90 seconds (outbox). The tests do not wait for this; they make the row due by hand.
- One relay thread. A merchant that always needs five seconds limits us to about twelve notifications a minute. Not measured, only calculated.
- `SIGKILL` of the application says nothing about a power failure of the database server. The test database runs with `fsync` off.

## In an interview

"I cannot put an HTTP call and a commit into one transaction, so I write the message into the same transaction as the capture and send it later. If I die after sending, I send again with the same id. I have a test that kills the real application at that point and shows the second delivery."
