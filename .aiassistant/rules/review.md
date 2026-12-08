---
apply: always
---

# Review

Prioritize findings over summaries.

Look first for:

- invalid or missing state-transition checks, and requested actions that bypass an already-due terminal outcome
- deadline comparisons without explicit boundary semantics (`now < deadline` allowed, `now >= deadline` due)
- lock-order inversions, eligibility decided before locking, and lock leaks or incorrect `ActiveEngagementLock` updates
- committed mutations followed by an unchecked exception in the same transaction
- non-idempotent scheduler or HTTP replays and duplicated side effects
- GET/status endpoints with side effects
- controller logic that belongs in services, scheduler logic that duplicates services, repository queries that encode business decisions
- authentication/current-user bypasses
- schema/entity/DTO/OpenAPI mismatches and edited applied migrations
- missing tests or missing manual verification for changed business behavior

Report issues with file and line references when possible.
