# 0003. Store money as whole minor units

Status: accepted, 2026-12-17

## Context

Amounts must be exact and must never lose their currency.

## Decision

A `Money` value holds a 64-bit count of satang, always above zero, and a currency. Direction is a journal side and never a sign. `Money` has no arithmetic yet because nothing needs it; when it does, overflow and mixed currencies must fail. JSON amounts must be integers; Jackson's default of cutting off decimals is switched off.

## Alternatives rejected

- **`BigDecimal` and `NUMERIC`.** Correct, and needed for intermediate results of rate calculations. As a storage format it allows values such as 10.005 that cannot exist as money, and `equals` depends on scale.
- **`double`.** Cannot represent 0.10 exactly.

## Consequences

Every interface must say clearly that amounts are satang. Confusing baht and satang is a factor of 100, and no balance check can see it.
