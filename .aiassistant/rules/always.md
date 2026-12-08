---
apply: always
---

# Always

- `AGENTS.md` is authoritative. These rules summarize it for JetBrains AI Assistant; when they differ, follow `AGENTS.md`.
- Answer in the user's language.
- Use the current source, tests and `docs/` (index: `docs/README.md`) as the source of truth. `docs/commons/` is the canonical shared API/domain contract.
- Preserve the explicit state-machine architecture. Backend owns domain behavior, authoritative lifecycle state and deadlines.
- Prefer existing Kotlin/Spring patterns over new abstractions and keep changes scoped to the requested task.
- Do not introduce product behavior listed as not implemented in `docs/technical-debt-mvp.md` or `docs/technical-debt-prod.md` unless explicitly requested.
- Do not bypass services for state transitions, and do not mutate domain state directly from controllers, schedulers or repositories.
- Create work branches as scoped non-tracking branches from `origin/development` (`feature/`, `fix/`, `refactor/`, `chore/`, `docs/`, `test/`); never track or implement on `development`, `main` or `master`.
- Commit or push only when the task explicitly authorizes it. Never merge, open PRs, deploy or change infrastructure without explicit authorization for that action.
- Never print or commit secrets, tokens, private URLs or real user data.
