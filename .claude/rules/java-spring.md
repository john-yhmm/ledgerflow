---
paths:
  - "backend/src/**/*.java"
  - "backend/pom.xml"
---

# Java and Spring

- This is Spring Boot 4 and Jackson 3. Imports are `tools.jackson.*`, starters are `spring-boot-starter-webmvc` and friends. Older snippets from memory are often wrong: check the dependency's real API before using it.
- Use `RestClient` for HTTP calls and `RestTestClient` in tests. `RestTemplate` and `TestRestTemplate` are deprecated.
- Every outgoing HTTP call has a connect timeout and a read timeout, and runs outside a transaction.
- `@Transactional` only works through the Spring proxy. A call from the same class bypasses it. Put the transaction on a separate bean and catch its failures in the caller: a commit can fail after the method body has finished.
- Code that must join an existing transaction uses `Propagation.MANDATORY`.
- Time: the database's `now()` for scheduling and posting times; the injected `Clock` for webhook tolerance and for the day of a correction. Never `Instant.now()` directly.
- JSON: unknown fields are rejected on our own API and tolerated in provider events. Read amounts strictly. Jackson 3.1 turns `100000.99` into `100000` unless told otherwise, and `JsonNode.asLong()` hides type errors.
- Configuration goes through validated `@ConfigurationProperties` records. A missing or short secret stops the application at start-up.
- API errors are `ProblemDetail` with a stable error code. No stack traces, SQL or payloads.
- No Lombok. No new dependency without a reason written in the commit message.
