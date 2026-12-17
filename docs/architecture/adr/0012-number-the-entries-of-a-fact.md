# 0012. Number the entries of a fact, and correct by reversal

Status: accepted, 2026-12-17

## Context

A posted entry never changes, so a wrong one needs a reversal and a new entry. The old key allowed one entry per business fact. Simply loosening it would allow the same money to be posted twice: every single entry would balance, and no trigger would notice.

## Decision

Each entry has a `revision` within its fact. Odd numbers are postings, and each even number reverses the entry before it.

- `UNIQUE (posting_type, source_id, revision)`: an entry is reversed at most once and replaced at most once.
- A foreign key to the previous revision of the same fact: no gaps, so no new posting before the reversal exists.
- A deferred trigger: a reversal has the same lines as the entry before it, with the sides exchanged.
- A correction counts on the day it is made, and a reversal never before the entry it reverses. PostgreSQL checks both.

Operators cannot post freely. They ask for the entry of a captured payment to be corrected, and give a reason. The application works out the entry from the payment with today's posting rules, compares, and posts only if there is a difference.

## Alternatives rejected

- **Pointers (`reverses_entry_id`, `replaces_entry_id`).** More common and easier to read. They need about eight constraints to exclude the same mistakes, among them a reversal of a reversal, which numbers cannot express at all.
- **A revision number without the foreign key.** A bug could post revision 3 directly after revision 1, and the money would count twice.
- **An endpoint that reverses any entry.** It could leave a captured payment without a valid entry.
- **An endpoint that accepts accounts and amounts.** Flexible, but a typing error becomes a posted entry.
- **Dating the new entry on the day of the original.** The day would then be right, but reports for past days would change after somebody has used them.

## Consequences

- "Even means reversal" has to be known. The calculated column `is_reversal` makes queries readable.
- A query for captures must leave out reversed entries. Summing lines per account needs no change, because an entry and its reversal cancel out.
- If the posting rules change on purpose, every older entry differs from them and could be "corrected". Before that happens, rules need a start date (LF-014 asks for the same for rates).
- The database allows a history that ends with a reversal. The application never writes one.
