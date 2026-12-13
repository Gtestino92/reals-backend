# Reals Backend agent instructions

This file is the authoritative entry point for coding agents in this repository. `CLAUDE.md` only imports it, and `.aiassistant/rules/` summarizes it for JetBrains AI Assistant. Follow more specific nested `AGENTS.md` files where present.

## Shared Reals workflow

This repository's AGENTS.md is the entry point for local rules and shared workflow. The canonical shared policy is maintained separately in the private Reals Ops repository.

- Before implementing, reviewing or publishing changes, resolve the shared policy revision supplied by the coordinator. Read `../reals-ops/workflow/policy.md` and, for implementation (including manual changes), `../reals-ops/workflow/implementation.md`, relative to this repository's root. Use the exact authorized revision, not an assumed current local checkout. If no revision was supplied, obtain the canonical revision from the coordinator.
- An authorized remote coordinator may resolve those files through the GitHub connector at the same revision. If the sibling checkout is missing or stale, ask the owner to update it using the authorized personal Windows tooling, or obtain a bounded task-specific extract of the applicable rules at the expected revision from the coordinator. Do not fetch private context with native WSL work credentials or switch credentials to obtain access.
- If required shared instructions or authorization cannot be established, stop before editing, committing, pushing or taking operational actions; report the blocker. Read-only analysis may continue where safe. Do not bypass the shared policy or infer missing rules from memory.
- The shared policy applies together with the repository-specific rules below and any more specific applicable local instructions. Surface conflicts rather than silently overriding either. Keep shared workflow in Ops and repository-specific contracts, architecture, validation and QA here. Do not copy private Ops content into tracked public files.
- No direct writes to protected base branches, automatic merge, deployment or infrastructure/credential changes. Use authorized work branches only; never publish Reals with native WSL Git/GitHub CLI. Resolve the full identity and authorization policy before any publication.

## Reals Backend rules

### 1. Scope And Architecture

- Prefer the smallest coherent change that solves the requested problem.
- Follow existing controller, service, repository, DTO, mapper, configuration,
  and test patterns.
- Keep domain transition logic in services, not controllers, unless an existing
  path clearly uses another pattern.
- Avoid broad refactors and parallel abstractions that duplicate responsibility.
- Preserve unrelated first-chat, authentication, legal, profile, matchmaking,
  scheduling, safety, and account-lifecycle behavior.
- Avoid changing public contracts, navigation-equivalent backend flows, database
  schemas, or global architecture unless required.
- Stop and explain before making a substantially broader change than requested.
- Search all callers and related state-transition entry points before changing
  shared behavior; prefer `rg` and `rg --files`.
- Inspect affected tests, relevant workflows, and canonical docs before changing
  behavior, contracts, configuration, lifecycle, or local tooling.

### 2. State-Machine Analysis Before Implementation

- For statuses, lifecycle phases, expiration, scheduling, claims, approvals,
  cancellation, cleanup, or terminal outcomes, determine the transition model
  before coding.
- Identify owner aggregate, valid source states, valid target states, terminal
  states, transition precedence, authoritative timestamps, and exact boundary
  semantics.
- Identify the idempotency key, uniqueness mechanism, or replay guard.
- Identify every HTTP write, message write, scheduler, local tool, or cleanup
  path capable of causing the same transition.
- Identify scheduler/manual-write interaction and read-only cleanup behavior.
- Keep a transition/race checklist in working notes even when no file is added.
- Before applying a requested action, evaluate under the authoritative lock
  whether an earlier lifecycle transition is already due.
- A requested action must not bypass an already-due terminal outcome.

### 3. Exact Time-Boundary Rules

- Use explicit comparison semantics for every deadline.
- State whether equality belongs to the allowed side or the expired side.
- Default lifecycle rules to allowed only while `now < deadline` and due or
  expired when `now >= deadline`.
- Test immediately before the boundary, exact equality, and immediately after.
- Use the authoritative backend clock or an injected/explicit test clock.
- Do not use arbitrary sleeps in tests.
- Do not derive a phase deadline from a timestamp belonging to an earlier phase.
- Clamp or derive clocks from the correct phase start when earlier data may
  exist.

### 4. Canonical Lifecycle Calculations

- Keep each lifecycle rule consistent across write validation, status
  eligibility, scheduler candidate selection, locked scheduler revalidation,
  cleanup, tests, and documentation.
- Prefer one focused helper or policy for calculations shared inside a layer.
- Repository candidate queries may be broad enough to find possible work.
- Final transition execution must always be revalidated under lock.
- Query predicates and locked validation must not use contradictory deadline
  formulas.

### 5. Transaction Boundaries And HTTP Errors

- Never mutate state that must commit and then throw an unchecked domain
  exception from the same transaction merely to produce an HTTP error.
- If a request-triggered operation commits a lifecycle outcome that makes the
  requested action invalid, return a typed success/rejection result.
- Let the transactional service commit the lifecycle outcome; map rejected
  results to HTTP/domain errors only after the transactional call returns.
- Do not use broad `@Transactional(noRollbackFor = [...])` for domain runtime
  exceptions.
- Do not rely on self-invoked `REQUIRES_NEW`; Spring proxy semantics do not
  apply to self-invocation.
- Do not catch an exception inside a transactional integration test and assume
  preceding mutations will commit.
- Failures discovered before mutation may use normal domain exceptions.

### 6. Lock Ordering And Concurrency

- Identify the aggregate lock for every stateful transition.
- Use one deterministic lock order across HTTP writes, scheduled jobs, message
  writes, request expiry, and cleanup.
- Never introduce the reverse lock order in another path.
- Lock before terminal eligibility decisions and re-read mutable state after
  obtaining the lock.
- Reason about request versus scheduler, response versus expiration, message
  versus inactivity, duplicate request, repeated scheduler, and competing
  terminal-transition races.
- Prefer database constraints as the final concurrency backstop where practical.
- Document lock order in code or canonical architecture docs when not obvious.

### 7. Idempotency And Side Effects

- Lifecycle transitions and scheduler retries must be replay-safe.
- Duplicate HTTP requests must not extend deadlines or create duplicate rows
  unless explicitly required.
- Reliability, audit, notification, and Home-invalidation side effects must
  occur at most once per logical event.
- Reuse existing uniqueness and idempotency mechanisms.
- Terminal transitions must preserve their original terminal reason during
  read-only cleanup.
- Repeated processing of a terminal aggregate should become a no-op.

### 8. Read Endpoints And Status Contracts

- Keep GET and status endpoints side-effect free unless explicitly designed
  otherwise.
- Polling must not materialize entities, join users, award scores, or resolve
  lifecycle transitions.
- Status eligibility must use the current authoritative backend time.
- Due-but-not-yet-persisted transitions must disable already-invalid actions.
- Read responses must not claim that a transition was persisted when it was not.
- Do not trust clients to announce expiry or terminal state.

### 9. Database Migrations

- Use a new Flyway migration for schema changes.
- Never edit a migration that may already have been applied.
- Inspect the latest migration number before creating a migration.
- Add appropriate foreign keys, uniqueness constraints, and indexes.
- Use database constraints for invariants that must survive concurrent
  application instances.
- Consider existing data and nullability before adding non-null columns.
- Keep persistence enums and migration values synchronized.
- Update fixtures and local deterministic helpers when schema changes require
  it.

### 10. API And Compatibility

- Prefer additive contract changes when practical.
- Preserve existing response fields unless removal is explicitly approved.
- Preserve unknown-enum compatibility where existing contracts use it.
- Use server-authoritative timestamps for client countdowns.
- Add focused error codes for distinct conflicts; do not overload unrelated
  domain errors.
- Keep controllers thin and inspect affected consumers, DTO mappings, OpenAPI,
  and docs before contract changes.

### 11. Documentation And Local Tooling

- When behavior or contracts change, inspect affected canonical docs and local
  tooling.
- Treat pre-existing Bruno and local-tooling modifications as user-owned local
  state. Do not include, normalize, reorder, or rewrite them in unrelated
  features; modify Bruno only when the task explicitly requires it.
- Update architecture, configuration, API, OpenAPI, domain, state-machine,
  user-flow, reliability, lifecycle/manual test, local-development, and Bruno
  sources as applicable.
- Documentation must describe exact boundary and terminal semantics.
- Do not edit every document for every task; update only affected canonical
  sources.
- `docs/commons/` is mirrored byte-for-byte into `reals-app/docs/commons/`.
  When it changes, report the backend commit so Android can resynchronize; do
  not edit the Android copy from a backend task.

### 12. Testing Strategy

- Never run unfiltered `./mvnw test`.
- Never run `./mvnw clean test`.
- Never run `clean` merely as routine validation.
- Run only exact affected test classes or focused test methods.
- For native SQL, JDBC-specific queries, scalar projections, or custom
  projections involving date/time values, verify the actual
  PostgreSQL/Hibernate/JDBC materialized type with a real database integration
  test; do not assume the entity mapping type.
- PostgreSQL `timestamptz` native scalars may materialize as `Instant` even
  when the entity property is `OffsetDateTime`; convert explicitly at the
  application boundary rather than relying on casts.
- Require a real database check when introducing native date/time scalar
  queries, changing temporal projections, or relying on timezone/offset
  behavior.
- If complete-suite execution is genuinely required, stop, explain why, and ask
  the user to run it or leave it to CI.
- Run focused classes or methods with the Maven Wrapper, for example
  `./mvnw -Dtest=ExampleServiceTest test` (`mvnw.cmd` on Windows).
- Cover success, rejection, temporal boundaries, idempotent replay, duplicate
  calls, stale candidates, scheduler replay, competing transitions, and
  unrelated behavior when relevant.

### 13. Transaction-Commit Integration Tests

- Spring transactional integration tests can observe uncommitted state.
- Catching a runtime exception inside a test transaction does not prove that
  preceding mutations will commit.
- When an endpoint must persist a lifecycle transition and then return a
  conflict, cross the real transaction boundary.
- Use a pattern equivalent to `@Transactional(propagation =
  Propagation.NOT_SUPPORTED)`.
- Create committed fixture setup through `TransactionTemplate`.
- Then perform the HTTP request, assert the conflict, and verify database state
  in a new transaction.
- Do not require this pattern when no mutation must survive the error.

### 14. Scheduler Rules

- Lifecycle jobs must process bounded batches with deterministic ordering.
- Revalidate every candidate transactionally and skip stale candidates.
- Tolerate repeated execution and multiple application instances.
- Preserve one terminal winner and explicit precedence between processors.
- Avoid loading all due rows into memory.
- Do not treat control actions as conversational or business activity unless the
  relevant feature explicitly defines them that way.

### 15. Validation And Final Report

- Run `./mvnw -DskipTests compile` when code or configuration changes require
  compilation validation, plus the focused tests appropriate to the change.
- Inspect changed migration and contract files when present.
- In addition to the common report, state migration and contract changes (or
  that none were made), the transaction and lock approach for lifecycle
  changes, remaining manual scenarios, and `git status --short` /
  `git diff --stat`.
