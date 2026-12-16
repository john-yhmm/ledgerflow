# 0001. Build a modular monolith

Status: accepted, 2026-12-17

## Context

A captured payment and its journal entry must never disagree. The project has one developer and one deployable application.

## Decision

One Spring Boot application with one database. Modules are packages with a public API, one schema each, and boundaries checked by Spring Modulith in a test.

## Alternatives rejected

- **Microservices per domain.** Payment and ledger would need a distributed transaction or a saga, plus a process to detect when they disagree. That cost buys independent scaling and deployment, which nobody needs here.
- **A monolith without checked boundaries.** Boundaries that nobody checks disappear within months.

## Consequences

The application scales and fails as one unit. The boundary check reads Java types, so a SQL query into another schema would pass it.
