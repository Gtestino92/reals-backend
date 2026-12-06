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

## P0 - required before broader public exposure

### Production environment and release boundary

- Continue promoting immutable `master` ancestor SHAs only through the
  operational `Deploy AWS Prod` workflow; do not deploy `latest`, `master` or
  `development` tags.
- Complete the real production backup/restore procedure and restore drill. The
  repository workflow intentionally performs application rollback only and never
  automatic database rollback.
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

- Define production access for `/api/admin/**`: internal-only network, VPN/Zero
  Trust, MFA, Firebase custom claims or persisted admin roles. The current
  verified-email allowlist is acceptable for dev/MVP but is not a complete
  production access model by itself.
- Define operator runbooks for report triage, evidence handling, penalty
  confirmation, abusive-report dismissal, correction, appeal and audit review.
- Define child-safety legal/operational workflows before public users: specialist
  review ownership, escalation criteria, external-authority reporting, CSAM/CSAE
  handling, preservation rules and user communications.
- If a browser-based admin UI is introduced, configure restrictive CORS for the
  official admin origin only. CORS is not a substitute for authentication,
  authorization, MFA or network controls.

### Rate-limit and edge configuration

- Verify the production Nginx/reverse-proxy client-IP boundary before enabling
  dedicated password-reset or persistent provisioning quotas. The pre-auth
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
  safety report and profile-photo review endpoints.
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

- Deploy the scheduling snapshot endpoint before switching Web to it. Until a
  client adopts it, that client still pays for the legacy reads. Android and
  older Web builds can continue using the individual endpoints.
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
- AWS dev and prod deployments are implemented through GitHub Actions, GHCR
  immutable SHA images, GitHub OIDC, SSM Run Command, EC2 Docker replacement,
  readiness checks and host-side automatic application-image rollback.
- Production is deployed in `us-east-2` with a dedicated EC2 backend instance,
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

**Status:** Provider-independent shared contacts are implemented behind disabled defaults. Client integrations and contact-based exclusions are deferred.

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

Treat this as an independent feature sharing the contact normalization infrastructure.

- Allow users to exclude selected contacts or manually entered phone numbers from future matchmaking.
- Do not require general contact sharing to enable exclusions.
- Apply exclusions bidirectionally as a hard eligibility constraint when a verified phone-number association exists.
- Keep exclusion lists private and independently manageable.
- Define behavior for number changes, recycled numbers, existing interactions and exclusion removal.
- Do not conflate contact-based exclusions with existing irreversible user-pair safety blocks.
- Verified phone-number association is a prerequisite for reliable phone-based account exclusion.
- Never expose whether an excluded number belongs to a registered Reals account.
- Subtract numbers on either independent exclusion list from overlap and safely terminate existing non-finalized interactions without disclosing private reasons.

#### Cross-platform import strategy

Use a common backend contract and shared product semantics regardless of the import source.

Candidate sources:
- Browser Contact Picker API where supported, primarily Chrome Android.
- Google People API with minimal read-only OAuth scope, potentially covering iOS, Android and desktop browsers.
- Native Android contact selection when Android production work resumes.
- Optional user-selected vCard import as a compatibility fallback, subject to usability and privacy review.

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

#### Validation gates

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
