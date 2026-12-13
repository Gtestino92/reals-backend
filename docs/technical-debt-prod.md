# Production readiness / technical debt

This file tracks remaining production work and known decisions. It should not be
read as an architecture document or changelog.

## How to read this document

- Current behavior is documented in `docs/architecture.md`,
  `docs/configuration.md`, `docs/data-retention.md`, `docs/security-mvp.md`,
  `docs/user-reliability-score.md`, `docs/matchmaking-ranking.md`,
  `docs/operational-state-model.md`, deployment docs and `docs/commons/*`.
- If this document conflicts with code, migrations, configuration or canonical
  current-state docs, treat this document as stale and update it.
- P0 means required before broader public exposure or unresolved enough to keep
  as an explicit production risk after the initial production deployment. P1
  means required before meaningful public beta or sustained traffic. P2 means
  scale or operational hardening triggered by evidence. P3 means future product
  or architecture evolution that should not block the current single-instance
  production path.
- This document intentionally omits work that is already implemented unless a
  short implemented-foundation note prevents confusion about remaining debt.
- Security hardening (headers, CORS/HSTS, XSS, session threat model, App Check,
  supply chain, BOLA, media caching, secrets/log exposure, DAST, provisioning
  quotas) is owned by `docs/security-technical-debt.md`. Items here link to it
  instead of duplicating it.
- "Source check (2026-12)" notes record what backend source at `b7c359d` (and,
  where stated, Web `32b0a39` or Android `83e4ef7`) shows. They are not
  deployment or runtime verification.

## P0 - required before broader public exposure

### Production environment and release boundary

- Confirm the active production platform before the next release. The AWS
  production state in `docs/aws-prod-deployment.md` is documented history that
  was not re-verified in the December 2026 review; DEV now runs on Railway
  (`docs/dev-deployment.md`). Whatever the platform, promote only immutable
  reviewed `master` revisions, never `latest`, `master` or `development` tags.
  On AWS this means the `Deploy AWS Prod` workflow.
- Production backups and recovery: define backup scope, retention, RPO/RTO and
  ownership for PostgreSQL and the object store (including R2 if used), then
  complete and document a restore drill. Repository workflows perform
  application rollback only and never automatic database rollback. A restore
  must reapply finalized deletions, withdrawals and retired-key purges before
  serving traffic (see `docs/security-mvp.md#shared-contacts-and-third-party-privacy`
  and the data-retention items below). DEV (Aiven) backup and point-in-time
  recovery settings are also unverified.
- Keep Flyway migrations intended for production N-1 compatible as documented
  in `docs/aws-prod-deployment.md`; if a migration is not N-1 compatible, the
  production deploy must use `ROLLBACK_MODE=disabled`.

### Credential and template hygiene

- Keep committed Bruno environment templates placeholder-only. Real Firebase
  API keys, admin emails, passwords, ID tokens, refresh tokens and environment
  object ids must live only in ignored local files or secret stores.
- If any previously committed development credentials or tokens were real,
  rotate/revoke them outside this repository task before public exposure. Do
  not treat template sanitation as credential revocation.
- Re-run a repository secret scan before release and verify that deployment
  logs, Actuator responses and Bruno examples do not expose tokens, Firebase
  service accounts, private media URLs or passwords.

### Production photo analysis and activation

- Keep the current provider boundaries explicit: Sightengine moderation and real
  face presence are not legal identity verification, facial recognition, face
  matching, liveness, age assurance, minor detection or full-body detection.
- Decide the production fail-closed policy for provider errors
  (`PROFILE_PHOTO_MODERATION_FAIL_UPLOAD_ON_PROVIDER_ERROR`) and document the
  operational response for `NEEDS_REVIEW` backlogs.
- Maintain the temporary `PROFILE_MIN_FULL_BODY_PHOTOS=0` production stance
  until a real full-body/person-consistency detector exists.

### Account deletion and data retention

- Complete the post-recovery purge/anonymization policy for profiles, media
  metadata, media objects, chats, personal messages, blocks, penalties,
  reliability events, safety reports, evidence snapshots, audit events, legal
  actions, logs, metrics and backups.
- Decide exactly which records remain for safety, fraud-prevention, regulatory,
  audit or legal-evidence reasons after the recovery window ends.
- Define backup-retention and restore procedures so finalized deletions are not
  silently resurrected from database or object-store backups.
- For Google Play production distribution, publish a public account-deletion web
  resource and align Data safety disclosure copy with the actual 30-day recovery
  window and final retention policy.

### Backoffice and safety operations boundary

- Define the remaining production access model for `/api/admin/**`.
  Source check (2026-12): Google sign-in plus TOTP grants bound to one
  allowlisted UID and verified email, an allowlisted Web App ID and verified
  App Check are implemented (`AdminAccessService`, `docs/admin-auth.md`).
  Still open: network-level restriction (internal-only, VPN/Zero Trust) if
  required, more than one administrator, roles/scopes, and operator enrollment
  and recovery beyond the offline single-administrator procedure.
- Define operator runbooks for report triage, evidence handling, penalty
  confirmation, abusive-report dismissal, correction, appeal and audit review.
- Define child-safety legal/operational workflows before public users: specialist
  review ownership, escalation criteria, external-authority reporting, CSAM/CSAE
  handling, preservation rules and user communications.
- Configure restrictive CORS for the official production admin origin only.
  Source check (2026-12): the browser admin UI exists in Web (`src/admin`) and
  the backend origin allowlist is implemented (`ApiCorsConfiguration`,
  `REALS_CORS_ALLOWED_ORIGINS`); the production value is not set or verified.
  CORS is not a substitute for authentication, authorization, MFA or network
  controls.

### Rate-limit and edge configuration

- Verify the production ingress client-IP boundary (Nginx on the documented AWS
  path, or the Railway edge) before enabling dedicated password-reset or
  persistent provisioning quotas. The pre-auth
  limiter uses the [shared client IP resolver](security-mvp.md#rate-limiting-boundaries).
- Review public capacities for provisioning, password reset, message sends,
  profile-photo uploads/replacements and safety reports before opening traffic.
- Keep the current Caffeine limiter limitation explicit: it is per-instance. A
  gateway or distributed limiter is required if multi-instance traffic makes
  per-instance buckets insufficient.

### Legal document publication

- Replace placeholder legal content with legally reviewed production documents.
- Publish exact canonical document bytes at stable public URLs and preserve
  historical availability.
- Keep backend SHA-256 verification as the content-identity guarantee. URL
  naming conventions help operators but do not prove remote immutability.

## P1 - required before meaningful public beta/traffic

### Observability and alerting

- Select and configure the production metrics/logging backend. The application
  currently exposes request IDs, secured Actuator metrics, selected standard
  HTTP/JVM/process/Hikari meters and custom Micrometer meters for reads, App
  Check, rate limiting, scheduler runs/backlog, lifecycle deadline lag, media
  cleanup, affinity diagnostics and push delivery outcomes, but it does not configure Prometheus,
  Grafana, OTLP export, distributed tracing or alert routing.
- Add alerts for job failures, matchmaking backlog, stale active locks, failed
  media cleanup, failed notification delivery, DB connection saturation,
  repeated deadlocks, elevated auth/App Check failures, elevated rate limiting
  and high API latency.
- Add operational dashboards for the core funnel: time to first match,
  first-chat completion, visual approval, scheduling confirmation, second-chat
  attendance, safety reports, penalties, account deletion/reactivation and
  photo moderation backlog.

### Notification delivery operations

- Smoke-test FCM delivery in the production-like remote environment with the
  pinned Firebase Admin SDK and the production Android sender configuration.
  Unit tests pin local invalid-token mapping, but they do not replace this
  production-like smoke.
- Verify that Firebase `UNREGISTERED` and relevant invalid-registration errors
  are mapped to `invalidTokens` and disabled in PostgreSQL. The implementation
  exists, but the pinned SDK/environment behavior still needs production-like
  validation.
- Configure dashboards/alerts for the existing push delivery meters covering
  `SENT`, `FAILED`, skipped delivery statuses, invalid-token cleanup and
  provider exceptions.
- Define retry/backoff and operator response for transient provider failures.
  Current provider calls happen after preparation and before result
  persistence, so exact outbox semantics remain unresolved.
- Decide how stale prepared pushes should be handled when a user completes the
  action after preparation but before transport.

### Play distribution and App Check attestation

- Complete Google Play distribution testing with Play Integrity-backed App
  Check before claiming production distribution coverage. The manually validated
  Android `prodDebug` path used a registered App Check debug token and is not
  Play Integrity evidence.
- Register and verify the production Android app/signing configuration required
  by Firebase App Check and Google Play for the chosen distribution channel.
- Keep backend App Check enforcement enabled in `prod` while ensuring approved
  distribution builds can obtain valid non-debug App Check tokens.

### Safety and moderation operations

- Provide production-grade backoffice UX/tooling for the implemented backend
  safety report and profile-photo review endpoints. Source check (2026-12): Web
  `src/admin` already covers photo review, reports, appeals and diagnostics;
  production readiness, operator runbooks and deployed validation remain.
- Add pagination or cursor access to admin lists when report/photo-review volume
  outgrows the current bounded list shape.
- Define policy for admin-created reports optionally creating blocks or other
  containment actions. User-created reports already create directional blocks;
  admin-created reports currently do not.
- Define rejected-media retention, quarantine, deletion and reopen/override
  policies for profile-photo moderation.

### Calibration, fairness and abuse review

- Calibrate active Match capacity, active Connection capacity and rolling Visual
  Advancement capacity with production-like data. These mechanisms are
  implemented admission controls for new opportunities only; falling effective
  caps never retroactively cancel existing matches, visual reviews, connections
  or chats.
- Calibrate user reliability event weights, decay windows and capacity curves.
  Reliability events are the source of truth; there is no materialized score or
  cache currently.
- Review the feedback loop between reliability and opportunity access so low
  scores do not create unfair permanent starvation.
- Monitor enabled probabilistic ranking, user reliability and active affinity
  weighting with production data. Dev and prod defaults now use
  `PROBABILISTIC_WEIGHTED` with affinity `ACTIVE`; `local-firebase` remains
  `PROBABILISTIC_WEIGHTED` with affinity `SHADOW` for local observation.
- Calibrate fairness/market-liquidity guardrails for waiting-time relaxation,
  reliability similarity and bounded affinity influence as real usage data
  accumulates.

### Unverified and inactive account cleanup

- Decide whether unverified Firebase/backend accounts that never enter the
  social flow should expire or be disabled after a defined window.
- Coordinate local cleanup with Firebase Auth so users do not end up with a
  Firebase identity that cannot be explained by backend state.
- Add metrics for created, verified, expired, cleaned and failed-cleanup
  accounts. Photo upload and replacement now require verified email; profile
  creation/editing and match-filter edits remain allowed before verification.

### Production smoke coverage

- Preserve the current manually validated production coverage for readiness,
  authenticated requests, Firebase App Check, profile/photo operations,
  profile activation and security denial checks.
- Extend and document recurring production smoke coverage for matchmaking, Home
  polling, chat reads, notifications, safety reporting and account-deletion
  request/reactivation/finalization paths.
- Keep automated public smoke checks limited to readiness/ping.
  `/actuator/info` and `/actuator/metrics/**` must remain admin-only.

### Lifecycle deadline follow-ups (B1)

Status: the B1 lifecycle work is merged into `development` and is part of the
DEV deployment at `b7c359d`: deadline lanes (`8cc1b80`, PR #245) and the
corrective commits `5f1e0b5` and `9a859b3` (PR #246, merge `b7c359d`). They
added commit-before-reject for message writes and request-side settlements,
clock-after-lock for reactions, completion requests/decisions and inactivity
claims, one canonical earliest-deadline First Chat outcome for jobs and message
writes, and side-effect-free rejection of First Chat ordinary exits once a
deadline is due. Semantics are in `docs/commons/state-machine.md` and
`docs/configuration.md#lifecycle-deadline-lanes-b1`.

The B1-R follow-up (PR #248, merged into `development` as `47fb859`; hosted
deployment of that revision is not verified here) closes the residual
ordinary-exit item: First Chat ordinary
exits are admitted only by the canonical earliest-due resolver, so inactivity
that fell due first now returns `CHAT_ABANDONED` instead of `CHAT_EXPIRED`, and
a persisted `ABANDONED` First Chat also returns `CHAT_ABANDONED` on these
endpoints (Second Chat and safety mappings are unchanged). Each exit reads the
injected `Clock` once after the Chat lock and uses that timestamp for admission,
the mutual-cancellation request deadline, request and termination stamps and
the unilateral-close reliability thresholds. Real lock-wait coverage is in
`ChatLifecycleClockAfterLockPostgresIT`. No backend B1 lifecycle item remains
open in this section.

### Test reliability

- **Unexplained visual-fixture failures.** The phase-1 authorization
  assessment recorded a first-write `409` in an existing duplicate
  personal-message test and a block-history test stopping during visual fixture
  setup. Neither recurred on rerun and no root cause was established. Investigate
  test isolation and the original run environment before adding retries or
  timing changes. [Assessment](authorization-assessment-phase1.md)
- **`ChatMessageReactionIntegrationTest` reliability.** An earlier review
  flagged this class for a reliability follow-up; its failure mode is not
  recorded in this repository. B1-R source review found one ordering
  dependence: "aged out unreacted message is rejected" ordered three
  consecutive wall-clock sends, equal `sentAt` values order by random message
  id, and on the developer's Windows JDK 21 `OffsetDateTime.now()` advances in
  steps of about 0.5 ms, so a tie made the expected rejection depend on the
  ids. That fixture and the similar retry fixture now use explicit increasing
  send times. This is a demonstrated dependence, not a reproduced failure, so
  the original cause stays unconfirmed. When the class next fails, record the
  test method, environment and failure before adding retries.
- **Stale Flyway version in `ProductionReadinessPostgresIT`.** On
  `development` at `47fb859`, "postgres message-read baseline uses bounded
  pages and stable cursor ordering" asserts latest migration version `46`
  while `V52` ships, so it fails deterministically before its pagination
  assertions (CI does not run PostgreSQL classes). PR #249 fixed this test. It
  now checks that V30 applied, that no migration failed and that the V30 index
  is valid on `chat_messages (chat_session_id, sent_at, id)`.
- **PostgreSQL classes that share a cached Spring context.** Confirmed in
  December 2026 on `origin/development` (`83592d7`, Testcontainers 1.21.3) and
  unchanged after the Testcontainers 2 migration: running
  `AdminMfaPostgresIT`, `PermanentBanUniquenessPostgresIT`,
  `PhoneVerificationPostgresIT` and `ProductionReadinessPostgresIT` in one Maven
  invocation fails all six `ProductionReadinessPostgresIT` tests with
  "Connection refused" to an earlier class's container port. `PostgresITBase`
  stops its per-class container after each class, while Spring reuses a cached
  context whose datasource points at the stopped container. Each class passes
  when run alone. Fix by sharing one container per JVM (a singleton container
  started once) or by marking the context dirty after each class; until then,
  run `PostgresITBase` subclasses that share a context configuration in
  separate invocations. The same investigation found
  `MatchmakingLargeQueuePostgresIntegrationTest` failing deterministically
  ("missing table active_engagement_locks") because the H2-oriented
  `defer-datasource-initialization=true` test default ran schema validation
  before Flyway; fixed on `chore/dependency-management-ci-reliability`.

## P2 - scale/operational hardening triggered by evidence

### Data access and read models

- Add read models or projections only when measured Home aggregation, admin
  queues or lifecycle diagnostics justify them. Current Home supports full
  reads, `/api/me/home/pending`, `/api/me/home/status`, persisted versioning and
  shared snapshot loading.
- Add additional cursor pagination where payloads can grow beyond current
  bounded contracts. Chat messages already use cursor pagination by
  `sentAt ASC, id ASC` with `limit + 1` and `hasMore`.
- Add database diagnostics for cleanup failures and queue backlog if
  operational incidents or dashboard needs justify them. Manual read-only
  queries for stale connection locks and due-but-unprocessed second-chat
  deadlines live in `docs/lifecycle-diagnostics.sql`.

### Notification exactness

- Introduce an outbox/claiming model if duplicate or lost notification attempts
  become material. Current deduplication uses the
  `(userId, notificationType, aggregateId)` unique key and short persistence
  transactions, but the provider-send-before-result-persistence window remains.
- Add retries/backoff with bounded attempts and dead-letter/operator inspection
  if transient provider failures are observed.

### Multi-instance and queue scale

- Move rate limiting to a gateway or distributed store if per-instance Caffeine
  buckets are insufficient.
- Add parallel matchmaking workers only after queue volume, claim contention and
  job duration data justify it. Current jobs process bounded deterministic
  batches and revalidate under locks.
- Add Redis, SSE/WebSocket, push-driven refresh, or Home projections only when
  polling pressure and latency measurements require them.

### Scheduling read volume

- Source check (2026-12): the scheduling snapshot endpoint
  (`GET /api/connections/{connectionId}/scheduling-snapshot`,
  `SchedulingSnapshotService`) is implemented and included in the DEV
  deployment at `b7c359d`, and Web `src/scheduling/SchedulingSession.ts` uses
  it. Production deployment is unverified. Android and older Web builds still
  pay for the individual legacy reads.
- A disposable PostgreSQL 16 fixture measured 22 Hibernate statements for the
  six authenticated Web negotiation reads and 6 for one snapshot. Both counts
  include the Firebase token filter's user lookup and effective-ban check on
  every request. Calling the snapshot service directly used 4 statements.
  The fixture uses a synthetic verified token. Counts exclude
  JDBC transaction control, token verification latency and any separate Home
  reconciliation request.
- Home loads the caller's distinct submitted rounds for visible scheduling
  connections in one query. Full Home also fetches the eager gender preferences
  with the partner profiles. With zero, one and four scheduling connections,
  full Home used 14, 20 and 20 statements and pending Home used 7, 12 and 12.
  These are service-level counts with an existing Home status row.
  Partner count, proposal history and availability
  windows can still increase rows transferred. Measure response size, latency
  and pool occupancy under real polling concurrency after client adoption.

### SQL query-count and performance investigation (B2)

PR #249 merged the B2 implementation into `development` through commit
`3bf8011b43ce84d013199ac53d875e040f0ddf78`. Hosted validation remains open. All counts come from a disposable local PostgreSQL 16
container and use these terms:

- **JDBC statements**: SQL statements the application sends (measured).
- **Explicit transactions**: JDBC transactions with autocommit off that ran at
  least one statement; each adds a `BEGIN` and a `COMMIT` (measured).
- **Autocommit statements**: run without an explicit transaction; PostgreSQL
  wraps each in an implicit transaction, with no `BEGIN`/`COMMIT` round trip.
  They count as statements, not transactions.
- **Estimated server statements**: JDBC statements plus two per explicit
  transaction, an estimate of what `pg_stat_statements` with utility tracking
  would record. Not observed on a server.
- **Hosted `pg_stat_statements`**: none observed; see the verification
  procedure below.

These are statement counts, not measured CPU, memory, latency or
infrastructure-cost savings. Tests and fixture limits are in `docs/testing.md`.

**Request path (done).** Firebase admission reads one autocommit projection
(status, auth origin, effective-ban existence) instead of a user read and a
penalty read in two transactions, and reads the exact ban type and expiry only
for a banned account. History/media rechecks use the same projection, history
loads the chat once and Home reads only the profile columns it uses. Nothing is
cached across requests; every request re-reads authoritative state.

| Path (15 warm observations) | JDBC statements / explicit tx / estimated server, before | After | Estimated server reduction |
| --- | --- | --- | --- |
| Authentication filter, active non-banned account | 2 / 2 / 6 | 1 / 0 / 1 | 5 (83%) |
| `GET /api/me` | 3 / 3 / 9 | 2 / 1 / 4 | 5 (56%) |
| `GET /api/me/bootstrap` | 5 / 5 / 15 | 4 / 3 / 10 | 5 (33%) |
| `GET /api/me/home/status` | 3 / 3 / 9 | 2 / 1 / 4 | 5 (56%) |
| `GET /api/me/home` and `/home/snapshot` | 21 / 5 / 31 | 18 / 3 / 24 | 7 (23%) |
| `GET /api/me/home/pending` | 11 / 3 / 17 | 10 / 1 / 12 | 5 (29%) |
| `GET /api/chats/{id}` | 7 / 4 / 15 | 6 / 2 / 10 | 5 (33%) |
| Chat messages, initial page | 12 / 4 / 20 | 9 / 2 / 13 | 7 (35%) |
| Chat messages, incremental page | 13 / 4 / 21 | 10 / 2 / 14 | 7 (33%) |
| `POST` text message | 12 / 3 / 18 | 11 / 1 / 13 | 5 (28%) |
| `GET /api/connections/{id}/scheduling-snapshot` | 6 / 3 / 12 | 5 / 1 / 7 | 5 (42%) |

The filter row is the ordinary path for an active account without an effective
ban. A banned active account also reads the exact ban type and expiry (one
statement in its own transaction) before the `403`. Admin routes run their own
grant and MFA reads, which are not part of these counts. Endpoint rows include
the filter.

Warm median latency varied up to about 2.5x between runs of the same code on
Docker Desktop (for example `/api/me` 8.8-25.4 ms after versus 21.4 ms in the
single baseline run), so no latency improvement is claimed.

**Scheduler idle overhead (done).** ShedLock lock statements run in JDBC
autocommit (only when Hikari autocommit is verified) instead of one
`REQUIRES_NEW` transaction each, and the second-chat lanes run their candidate
queries in one read-only transaction per lane. Lock names, durations,
cadences, candidate queries, batch limits and per-candidate locked
transactions are unchanged. JDBC statements per run are unchanged; explicit
transactions fall. Per idle run, estimated server statements fell from 27 to 11
(deadline lane), 13 to 7 (retention lane), 9 to 5 for jobs whose body is one
transactional query, 7 to 3 for jobs whose body is one autocommit query, and
from 3 to 1 when another instance holds the lock. Every job still writes the
`shedlock` row twice per acquired run.

Coverage: 17 ShedLock-protected jobs were measured.
`AccountProvisioningCleanupJob` is also ShedLock-protected but is not created
when `scheduler.enabled=false`, as in the test context, so it was not measured
(hourly). `AdminGrantCleanup` is not ShedLock-protected (see below) and is
not included. For the 17 measured jobs at the configured cadences, one
instance sends about 130 idle JDBC statements/min in Dev and 100 in prod either
way; explicit transactions fall from about 119 to 21/min (Dev) and 97 to
19/min (prod), so estimated server statements fall from about 367 to 172/min
(Dev) and 294 to 138/min (prod), 53% fewer. These are local estimates, not
hosted observations or CPU, memory or cost savings.

The discovery transaction relies on READ COMMITTED, PostgreSQL's default and
the isolation the application uses: each candidate query takes its own
snapshot, as with one transaction per query. No pool, profile or Flyway
setting changes it. If the database or role default were raised to REPEATABLE
READ or SERIALIZABLE, all of a lane's candidate queries would share the first
query's snapshot. That is still correct, because every candidate is
revalidated under its aggregate lock and rows missed are found on the next run,
but rows committed during discovery could wait one extra cadence, and a
read-only SERIALIZABLE transaction could fail the run with a serialization
error, ending that lane run as a failing query does today.

Rejected or deferred:

- Reusing the filter's account snapshot in services, or caching bans, status,
  grants or eligibility across requests: rejected; it would let a stale
  snapshot replace authoritative reads.
- A pre-lock existence check or idle backoff: rejected; the existing
  candidate query already is the cheap check, and backoff would delay due work.
- Combining scheduler jobs or changing cadences, lock durations or the
  scheduler pool: out of scope.
- `chats (chat_type, status, timeout_at)` index: the frequent first-chat
  timeout and inactivity candidates use the `(chat_type, status, ...)` prefix of
  `idx_chat_second_chat_read_only_until` and filter `timeout_at`/activity in
  the local generic plan (sequential scans disabled, near-empty tables, so
  this shows index usability, not cost). Deferred until hosted plans or row counts show the filter
  matters; no migration was added.
- The message `INSERT` is preceded by a Hibernate merge `SELECT`, and the send
  path reads `chat_decisions` twice: one statement each, deferred because both
  touch lifecycle write paths.
- `AdminGrantCleanup` is scheduled without ShedLock on every instance when the
  scheduler is enabled. Observed only; not changed.

**Hosted DEV verification (not performed).** Read-only; do not reset
statistics or change extensions. Compare one window before and one after
deploying a B2 revision, each at least 30 minutes, at similar traffic:

1. Record the deployed revision (`/actuator/info` with an admin token) and the
   window start/end.
2. If `pg_stat_statements` is already available, snapshot `queryid`, `calls`,
   `total_exec_time` and `rows` for statements matching `shedlock`,
   `has_effective_ban`, `from penalties`, `from users`, `BEGIN` and `COMMIT` at
   window start and end, and compare the deltas per minute. If it is not
   available, record that and use the metrics below.
3. Scheduler: compare `reals.scheduler.job.runs` per job per minute, p95 of
   `reals.scheduler.job.duration`, `reals.lifecycle.deadline.lag` and
   `reals.scheduler.job.backlog_remaining`; run
   `docs/lifecycle-diagnostics.sql` once per window for due backlog.
4. Requests: p50/p95 server latency for `/api/me`, `/api/me/home`,
   `/api/me/home/status`, chat messages and the scheduling snapshot, plus
   401/403 counts, which must not change.
5. Runtime: Hikari active/idle/pending connections and acquisition time, JVM
   heap and process CPU, container memory and CPU.
6. Record revision, date, window and results here, and say which differences
   could come from traffic instead of B2.

### Runtime resource and cost measurements

- Committed configuration at `b7c359d`: the `Dockerfile` sets no JVM memory
  options and no profile sets a Hikari pool size, so the Spring Boot defaults
  apply unless the host environment overrides them.
- Historical observations reported by the developer from earlier hosted DEV
  work (not recorded with revision, date or method in this repository, and not
  re-verified): a Hikari pool of maximum 5 / minimum idle 1 was used to stay
  within Aiven PostgreSQL connection limits; process VmRSS dropped from about
  975 MB to about 614 MB after memory tuning; Railway showed memory pressure
  before that tuning. Whether those settings are applied in the current Railway
  service (for example through environment variables) is unverified.
- No current memory, CPU, connection-pool or provider-cost measurement is
  recorded for any hosted environment.
- Before sizing production or adding instances, measure heap and container
  memory, CPU, Hikari pool occupancy against the database connection limit,
  scheduler run duration and monthly cost for the backend host, PostgreSQL,
  object storage and Firebase under representative load. Record the results
  with their environment, revision and date.

### Reliability score cache

- Add a TTL or materialized reliability-score cache only if event-sourced score
  reads become expensive. The cache must be reconstructable from
  `user_reliability_events` and invalidated on event creation and cleanup.
- Do not turn reliability into a public reputation system, safety sanction or
  deterministic eligibility tier without a separate product/security decision.

### Storage and media delivery

- Consider direct-to-S3 upload, generated thumbnails/previews or CDN behavior
  only if backend bandwidth, image latency or object-store load justifies the
  added contract and operational complexity.
- Keep old-object cleanup durable and retryable through `media_cleanup_tasks`;
  add dashboards and manual repair tooling if failed tasks occur.

## P3 - product/architecture evolution

### Matching product evolution

- Replace the current binary `BasicCompatibilityScorer` with gradual
  compatibility only after there is a clear optimization target and evaluation
  data.
- Keep ML-based matching, popularity scoring, attractiveness scoring, ELO-like
  ranking and gamified reputation badges out of initial production unless the
  product direction explicitly changes.
- Consider canonical city/locality reference data, geospatial indexing or
  PostGIS if markets need structured city selection or distance queries outgrow
  current SQL/filtering.

### Profile authenticity evolution

- A real profile-authenticity provider remains future work unless the product
  decides authenticity verification is required. The current provider `none`
  fails in `prod` instead of granting `VERIFIED`.
- Future authenticity work needs a live-reference capture contract, freshness
  and liveness rules, provider/model pinning, thresholds, provider access to
  current photo bytes, privacy/biometric review, provider metadata, retry
  behavior and a `NEEDS_REVIEW` operations path.
- Keep authenticity separate from moderation, legal identity verification, KYC,
  age assurance and full-body detection.

### Future moderation capabilities

- Add automated child-safety detection, CSAM/CSAE tooling, age estimation,
  richer content policy, system-created safety reports or automatic penalties
  only after legal, privacy, safety and operator workflows are defined.
- Add unblock/correction flows for manual blocks if product support requires
  reversing durable pair exclusions.

### Infrastructure evolution

- Introduce Terraform/CDK, Kubernetes, Helm, autoscaling, sharding or service
  decomposition only when production operations require repeatable
  provisioning, multiple services or scaling beyond the current monolith.
- Revisit CSRF only if the backend introduces browser-managed sessions, cookies
  or form login. The current API remains stateless bearer-token based.

## Implemented foundations / assumptions

- Chat ownership is split across `ChatService`, `ChatAccessService`,
  `ChatMessageService`, `FirstChatResolutionService`, `ChatLifecycleService`,
  `ChatExitService`, `SecondChatLifecycleService` and
  `SecondChatConversationLifecycleService`. Do not describe message writes,
  first-chat decisions or lifecycle jobs as owned by an old monolithic
  `ChatService`.
- Profile ownership is split between `ProfileService` for profile-level state
  and `service.photo.ProfilePhotoService` for photo reads, upload, replacement,
  deletion, reorder, activation photo validation, storage coordination, durable
  cleanup coordination and photo-mutation consequences.
- `PUT /api/me/profile/photos/reorder` is implemented. Backend profile-photo
  reordering is not remaining production debt.
- Firebase password and Google sign-in providers are represented through
  Firebase ID tokens and backend-owned `authOrigin`. Future debt is provider
  linking/operational policy, not basic Google/Firebase provider support.
- Profile activation requires verified Firebase email. Profile photo upload and
  replacement also require verified email before the backend reads or processes
  the file. Profile creation/editing, photo delete, photo reorder and
  match-filter edits do not require verified email.
- The shared push preparation/persistence/sender workflow exists through
  `PushRecipientPreparationService`, `PreparedPushCommand`,
  `PreparedPushCommandProcessor`,
  `PushNotificationDeliveryPersistenceService`,
  `NotificationProviderDispatcher` and `service.notification.sender`.
- Account deletion request containment, 30-day recovery and Firebase/local
  finalization are implemented. The remaining debt is final purge,
  anonymization and retention policy after recovery.
- The shared DEV backend runs on Railway with Aiven PostgreSQL, Cloudflare R2,
  Cloudflare Pages and Firebase (`docs/dev-deployment.md`).
- Manual AWS dev and prod deployment workflows exist in the repository through
  GitHub Actions, GHCR immutable SHA images, GitHub OIDC, SSM Run Command, EC2
  Docker replacement, readiness checks and host-side automatic
  application-image rollback.
- Documented historical state, not re-verified in the December 2026 review:
  production is deployed in `us-east-2` with a dedicated EC2 backend instance,
  private PostgreSQL RDS, private S3 profile-photo bucket, DNS/HTTPS/TLS,
  Nginx, production Firebase configuration and enforced backend Firebase App
  Check. `Deploy AWS Prod` deployments and production Flyway migrations have
  succeeded.
- Production has been manually validated for Android `prodDebug` with a
  registered App Check debug token, authenticated auth/profile/photo flows,
  activation, Sightengine-backed real photo uploads and security denial checks
  for missing/invalid Auth/App Check and normal-user access to admin/Actuator
  surfaces. This does not prove Google Play / Play Integrity distribution.


### Shared social contacts and contact-based exclusions

**Status:** Provider-independent shared contacts are implemented in the backend behind disabled defaults. Web implements three client sources behind default-off provider flags: Google Contacts (People API), the browser Contact Picker and local vCard import (see reals-web `docs/deployment.md#shared-contact-providers`). Remaining: iOS validation of the Web sources (P3.15 iOS vCard/Contact Picker integration is deferred), native Android contact integration and the production release gates below.

**Product goals**

- Increase interpersonal trust through shared social context without revealing counterpart identity before visual review.
- Allow users to avoid unwanted encounters with people they already know.
- Preserve voluntary participation and the existing conversation-first product model.

#### Shared contacts

- Offer an optional, explicitly consented contact-import feature.
- Encourage participation by explaining its benefits, without making contact sharing a registration or matching requirement.
- Allow users to select, exclude, refresh and remove their imported contacts.
- Require bilateral participation before exposing shared-contact information.
- Display the match-time shared-number range only in authorized First Chat. The ranges are 1 to 5, 6 to 10, and more than 10.
- Never expose contact names, phone numbers, social handles or individual contact identities to the counterpart.
- Evaluate shared contacts as a bounded positive matchmaking-ranking contribution, not a hard eligibility requirement.
- Do not penalize users who decline participation or have no shared contacts.
- Evaluate membership inference against the fixed bucket and generation invalidation policy before real-world rollout.

#### Contact-based matchmaking exclusions

**CONTACT-EXCLUSION-01 is DEFERRED by product decision (2026-12-12).** Implementation is outside the current feature cycle. Reconsider once phone-verification adoption, provider coverage and product maturity justify it. The intended feature shares contact normalization infrastructure.

- Allow users to exclude selected contacts or manually entered phone numbers from future matchmaking.
- Do not require general contact sharing to enable exclusions.
- Apply exclusions bidirectionally as a hard eligibility constraint when a verified phone-number association exists.
- Keep exclusion lists private and independently manageable.
- Product decisions remain open on number changes and recycling, handling existing interactions, and how users review, edit or remove exclusions.
- Do not conflate contact-based exclusions with existing irreversible user-pair safety blocks.
- Exclusions cannot guarantee avoidance of people without a matching verified phone association.
- Never expose whether an excluded number belongs to a registered Reals account.
- Subtract numbers on either independent exclusion list from overlap. Preserve the privacy of exclusion reasons in any future handling of existing interactions.

#### Phone verification roadmap

Phone ownership verification is implemented behind DEV-only safeguards. The optional Telegram backend requires a compatible reviewed Web callback, explicit DEV configuration and end-to-end provider QA. Firebase production activation remains blocked on the [phone verification production requirements](phone-verification.md), including auxiliary-account safeguards, test-number cleanup, real-SMS delivery and abuse controls, privacy review and production-like QA.

#### Cross-platform import strategy

Use a common backend contract and shared product semantics regardless of the import source.

Sources and current client status (2026-12, from reals-web `32b0a39` and reals-app `83e4ef7` source):
- Browser Contact Picker API where supported, primarily Chrome Android — implemented in Web (`VITE_CONTACT_PICKER_ENABLED`, default off).
- Google People API with minimal read-only OAuth scope, potentially covering iOS, Android and desktop browsers — implemented in Web (`VITE_GOOGLE_CONTACTS_ENABLED`, default off); OAuth approval, third-party data policies and iOS coverage still need validation.
- Optional user-selected vCard import as a compatibility fallback — implemented in Web (`VITE_VCARD_CONTACTS_ENABLED`, default off); iOS validation pending.
- Native Android contact selection — not implemented; Android does not consume the shared-contacts API yet.

Prefer browser capability detection over platform-specific product implementations.

Google People API feasibility, OAuth approval requirements, third-party contact-data policies and iOS coverage must be validated before selecting it as a production integration.

Instagram integration and scraping-based approaches are not planned.

#### Privacy and security requirements

- Normalize phone numbers consistently, including international numbering and ambiguous regional formats.
- Deduplicate normalized identifiers.
- Persist only server-generated, versioned HMAC-SHA256 digests using dedicated protected key material.
- Do not persist original phone numbers, contact names or unnecessary address-book attributes in the imported-contact store.
- Do not use unkeyed phone-number hashes as a privacy mechanism.
- Treat contact digests as pseudonymous personal data, not anonymous data.
- Prevent raw contact information from entering logs, analytics, traces, durable browser storage or debugging artifacts.
- Define consent, revocation, deletion, retention, key rotation and derived-data invalidation.
- Review third-party contact rights and non-user opt-out mechanisms.
- Prevent contact enumeration, arbitrary pair queries, repeated membership probing and fabricated contact-list abuse.
- Establish legal and provider-policy feasibility before processing real address books.

#### Performance and architecture

- Do not call external contact providers during matchmaking execution.
- Calculate overlap only between otherwise eligible candidates.
- Avoid unbounded all-pairs social graph materialization.
- Evaluate indexed intersections, bounded batching and safe derived-data caching.
- Do not add repeated contact-overlap queries to ordinary chat or Home polling.
- Keep revocation and exclusion enforcement authoritative.
- Review storage growth, query plans and connection-pool impact before enabling the feature.

#### Validation gates (production release gates)

Shared-contact processing stays disabled by default until these gates and the release review in `docs/security-mvp.md#shared-contacts-and-third-party-privacy` (legal basis, consent wording, retention and backup expiry, non-user objection and deletion) are complete. Only synthetic selections may be processed before that sign-off.


- Synthetic cross-platform proof of concept.
- OAuth/provider-policy and privacy review.
- Consent withdrawal and complete deletion tests.
- Cross-account isolation and enumeration-resistance tests.
- Matchmaking eligibility, ranking fairness and concurrency regression coverage.
- Verify that no participant information reveals counterpart identity before visual review.

### Identity and authenticity verification evolution

Identity verification remains a separate future initiative.

- Distinguish legal identity verification, account ownership, facial authenticity, liveness and behavioral reliability.
- Evaluate document-based identity verification, including DNI where appropriate, as a separate product and privacy decision.
- Facial verification or face-check implementation is not part of the current roadmap increment.
- Do not represent shared contacts or verified phone ownership as proof of legal identity.
- Social endorsements or third-party testimonials are not currently prioritized.

Provider selection, biometric-data handling, retention, fraud resistance, costs and user experience require a dedicated design phase.
