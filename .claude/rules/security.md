---
paths:
  - "backend/src/**/*Security*.java"
  - "backend/src/**/*Webhook*.java"
  - "backend/src/**/*Controller.java"
  - "backend/src/main/resources/**"
  - "backend/db/bootstrap/**"
  - "compose.yaml"
  - ".env.example"
  - ".github/**"
  - "docs/security/**"
---

# Security

- Webhook order: limit the size, check header format, verify timestamp and signature over the raw bytes, store, answer. Parsing comes later, in the worker.
- Compare signatures with `MessageDigest.isEqual`. Create a new `Mac` for each call; it is not thread-safe.
- Reject a request that repeats a signature header.
- The security chain denies by default. A new endpoint needs a rule, a row in `docs/security/authorization-matrix.md` and a test for the refused case.
- Every operator change writes an audit row in the same transaction, with a reason where the matrix says so.
- Log error codes and ids. Never log bodies, signatures, secrets or passwords.
- Secrets come from the environment. `.env.example` holds names and empty values only.
- The application runs as `ledgerflow_app` and never sees the owner or superuser password.
- Everything listens on 127.0.0.1.
- GitHub Actions: pin to a commit SHA, `permissions: contents: read`, no secrets.
- Update `docs/security/threat-model.md` when a change adds an entry point, a secret or a trust boundary.
