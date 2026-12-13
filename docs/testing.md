# Testing

Automated tests live under:

```text
src/test/kotlin/com/reals/backend/integration
```

The normal suite uses Spring Boot integration tests with the `test` profile and
H2 in-memory PostgreSQL compatibility mode. It does not require Docker.

PostgreSQL-specific verification is explicit and, like every local run, focused
on the affected classes (see [Running Tests](#running-tests)):

```bash
./mvnw -Dtest=<AffectedPostgresIT> test
```

PostgreSQL tests use Testcontainers with `postgres:16-alpine`, run real Flyway
migrations, validate the JPA schema with `ddl-auto=validate`, and fail when
the explicitly requested PostgreSQL environment cannot run. The PostgreSQL
suite is targeted rather than exhaustive.

Testcontainers 2.x is used (version property `testcontainers.version`, aligned with
Spring Boot's managed version). Its modules are prefixed: `testcontainers-postgresql`
and `testcontainers-junit-jupiter`. Use the non-generic
`org.testcontainers.postgresql.PostgreSQLContainer`; the 1.x-style generic
`org.testcontainers.containers.PostgreSQLContainer<SELF>` is deprecated, so the
former `KPostgreSQLContainer` Kotlin self-type subclass is no longer needed.
`@Testcontainers`, `@Container`, `GenericContainer` and `Wait` keep their packages.

Structure:

- `integration/support`: shared fixtures and base classes. `BaseIT` is the common service-level base; `ControllerIT` adds `MockMvc` and HTTP authentication helpers.
- `integration/service`: service-level integration tests. These load the Spring context and execute real services, repositories, JPA mappings and transactions against H2, then assert persisted state.
- `integration/controller`: HTTP/controller integration tests. These use `MockMvc` to validate routing, JSON request/response shape, status codes, exception mapping, security/current-user resolution and controller wiring without duplicating every business flow.

## Why Integration Tests First

Unit tests are still useful for pure logic, for example compatibility scoring or future trust-score calculations. They are less useful for the current end-to-end user flow because the highest-risk bugs have appeared at boundaries:

- entity/schema mismatch
- transaction and state transition coupling
- lock creation/release
- repository queries
- service orchestration across match, chat, visual review, connection and scheduling

For those cases, service-level integration tests catch more realistic regressions than mocks. Controller integration tests are intentionally smaller and focus on the HTTP contract.

## Current Coverage

`HappyPathIntegrationTest` covers:

- happy path from profile creation to closed connection

`UserFlowGuardrailIntegrationTest` covers:

- profile activation photo requirements
- draft profile queue rejection
- duplicate chat decision rejection
- visual approval requiring partner-message read receipt
- non-participant chat message rejection
- non-participant scheduling proposal rejection
- own-proposal acceptance rejection
- configured scheduling proposal-list maximum

`UserFlowAlternateOutcomeIntegrationTest` covers:

- chat rejection state and lock release
- visual rejection without connection creation
- incompatible queued users producing no match
- matchmaking candidate-pair filtering, candidate limit behavior and FIFO tie-breaking
- second-chat slot auto-confirmation across ordered proposal lists
- scheduling preference tie-breaks and explicit partner proposal rejection
- scheduling failure after max rounds

`ChatExitIntegrationTest` covers:

- mutual first-chat cancellation without penalties
- mutual cancellation rejection and timeout closing the chat without penalties
- pending mutual cancellation blocking requester/responder message sends without creating messages or changing `lastMessageAt`
- pending mutual cancellation preserving message reads, exit-request reads and same-requester idempotency
- safety cancellation without an automatic permanent block, plus explicit report/manual block behavior
- unilateral second-chat cancellation penalty behavior

`FirstChatGuidanceIntegrationTest` covers:

- first-chat guidance initialization, deterministic catalog selection, advancement and completion
- pending mutual cancellation blocking guidance next requests without changing guidance state

`ChatMessageConcurrencyIntegrationTest` covers:

- serialized concurrent message writes in one active first chat
- single activation when concurrent messages enter an available second chat
- message sends racing mutual cancellation request creation through the shared chat-row lock

`UserSoftDeleteIntegrationTest` covers:

- soft deletion state, Firebase disable/revocation integration boundary and recovery window behavior
- active engagement closure and lock release
- reactivation without reopening previous matches/connections

`ProfilePhotoFileControllerIntegrationTest` covers:

- multipart upload and replace flows
- storage-key-backed read URLs generated at response time
- object deletion when a stored photo is deleted or replaced
- file validation errors and ownership checks

`SchedulerFlowIntegrationTest` covers:

- matchmaking job processing from queue to first chat
- inactive chat detection
- first-chat timeout expiration
- visual phase expiration
- scheduling timeout
- scheduled second-chat availability before activation
- second-chat activation on user entry or first message

Controller integration tests cover representative HTTP contract checks for:

- `ProfileController` and `MeController`: authenticated current-user resolution and profile creation JSON.
- `AffinityQuestionAnswerController` and `ReferenceController`: private current-user affinity answers, authenticated catalog reads, legal write gates and absence of scoring policy internals from responses.
- `MatchController`: chat decision response, conflict mapping and personal-message write.
- `ConnectionController`: proposal submission, negotiation confirmation and proposal validation errors.
- `ChatController`: sending/listing messages, non-participant rejection and mutual cancellation over HTTP.
- `ProfilePhotoController`: multipart profile-photo upload/replace and stable photo error codes.

Bruno also includes manual HTTP collections that are convenient to run against the local application:

- `01 Happy Path`: successful user flow through second chat.
- `02 Not Happy Paths`: technical negative checks and guardrails, mostly expected 4xx responses.
- `03 Alternate Outcomes`: valid business outcomes that stop before a successful second chat, such as first-chat rejection, visual rejection, scheduling failure after max rounds and incompatible queued users.
- `04 Timeout Outcomes`: local-only manual checks for deadline-driven jobs. These use `/api/local-dev/timeouts/...` to move deadlines into the past and `/api/local-dev/jobs/.../run` to trigger the real jobs deterministically.

`/api/local-dev/...` endpoints are exposed for `local-nodb`,
`local-postgres`, `local-firebase` and `dev`. They are unauthenticated only in
local execution profiles, including `local-firebase`, so Android/Firebase
manual flows can process queued pairs and trigger jobs locally. In hosted
`dev`, the same tooling requires the explicit flag and verified Google (or explicitly enabled DEV password), Web App Check and TOTP administrative credentials. Local-dev endpoints are denied in production.

`POST /api/me/local-dev/email-verification` is different: it is a local
Firebase helper under the authenticated `/api/me/**` boundary, not the
unauthenticated `/api/local-dev/**` tooling namespace. Focused tests cover its
`local-firebase` plus property exposure gate, absence from non-local-Firebase
profiles, Firebase Admin update delegation, and the existing verified-email
guards for photo upload/replacement and profile activation.

Firebase App Check has focused unit and WebMvc tests for JWT verification,
filter modes, route exclusions, filter ordering and profile startup behavior.
They generate local RSA keys and never contact Firebase JWKS. Use:

```text
.\mvnw.cmd "-Dtest=FirebaseAppCheck*Test,NimbusFirebaseAppCheckVerifierTest" test
```

Affinity-question tests are intentionally focused:

- catalog unit tests validate startup-failure rules, required visible
  categories, enabled-flag/policy consistency, matrix completeness/exact
  keys/symmetry, range checks, unsupported answer types and
  sensitive-question wording boundaries;
- service integration tests cover private answer create/update/delete,
  idempotent partial PATCH semantics, duplicate question rejection, invalid
  question/option errors, stale/deprecated answer deletion, ownership
  isolation, `DRAFT` and `ACTIVE` profiles, missing profile behavior,
  serialized write behavior and the database uniqueness invariant;
- pure evaluator tests cover neutral missing answers, shared-domain evidence,
  low-interest non-reward, taste differences, constructive-conversation
  potential, ordinal extreme negatives, semantic-version mismatch, symmetry and
  declared output ranges.


Profile-question tests are intentionally focused:

- catalog unit tests validate the bundled Spanish resource, startup-failure
  rules, stable id boundaries, single-line prompts, unique ids/orders, positive
  versions and inactive-question filtering;
- service integration tests cover create/update/delete, idempotency, answer
  normalization, 160-character boundaries, stale semantic-version behavior,
  selection replacement, compaction, repository constraints and profile-status
  invariants;
- controller and visual-profile integration tests cover authenticated catalog
  reads, private current-user API shape, legal write gates, stable error codes,
  visual access ordering and privacy boundaries for selected versus unselected
  answers.

The App Check filter is expected between the pre-authentication rate limiter
and `FirebaseTokenFilter`. In `DISABLED` mode it does not require or verify the
header. In `MONITOR` it allows missing, invalid and temporarily unverifiable
tokens while recording bounded diagnostics. In `ENFORCED` it returns stable
`401`/`503` errors before Firebase authentication.

## Running Tests

Local runs are always focused. Follow the testing rules in the repository
`AGENTS.md`:

- Never run unfiltered `./mvnw test` or `./mvnw clean test`, and do not run
  `clean` as routine validation.
- Run only the exact affected test classes or methods with `-Dtest`.
- If a complete-suite run is genuinely required, leave it to CI or ask the
  developer to run it.

From a shell with Java configured:

```text
./mvnw -Dtest=ChatControllerIntegrationTest test
./mvnw "-Dtest=ChatControllerIntegrationTest#<method>" test
./mvnw -DskipTests compile
```

On Windows use `.\mvnw.cmd` with the same arguments.

`-Dtest` overrides the Surefire excludes, so PostgreSQL classes (`*PostgresIT`,
`*Postgres*IntegrationTest` and the two migration tests) also run through
`-Dtest=<Class> test` when Docker is available. The `postgres-it` profile adds
them to Failsafe; combine it with filters, for example
`./mvnw -Ppostgres-it -Dtest=<UnitTest> -Dit.test=<PostgresIT> verify`. An
unfiltered `-Ppostgres-it verify` runs the whole Surefire suite as well, so it
is a complete-suite run.

Historical note: for the mutual-exit chat-locking change, the developer ran
the full Maven suite once locally and it passed. That was an explicit developer
decision, not routine validation.

The PostgreSQL classes cover targeted production-readiness checks:

- Home query-count shape on real PostgreSQL.
- Bounded chat-message initial and incremental reads, including UUID tie-break pagination and V30 index state.
- Concurrent writes in one first chat.
- Concurrent activation of one available second chat.
- Concurrent Firebase provisioning with PostgreSQL unique constraints.
- Request statement budgets (`RequestStatementBudgetPostgresIT`): exact JDBC
  statements and explicit transactions per authenticated hot path through the real
  Firebase filter (token verification mocked at the verifier seam), plus
  admission ban-boundary, deleted-account, unknown-identity and
  provider-binding semantics. It prints `B2-REQUEST` lines with warm median and
  p90 latency; latency is printed only, never asserted.
- Scheduler statement budgets (`SchedulerStatementBudgetPostgresIT`): every
  ShedLock-protected job created in the test context idle through its real
  `@SchedulerLock` proxy, before/after lock-provider costs, held-lock skips,
  an eight-instance lock race, release after failure, the transactional
  fallback with an isolated autocommit-disabled pool, READ COMMITTED discovery
  isolation, second-chat batch/backlog bounds, per-statement snapshots and
  terminal replay. It prints `B2-JOB`, `B2-LOCK` and `B2-PLAN` lines.
- Message-read readiness (`ProductionReadinessPostgresIT`) checks that V30
  applied, that no migration failed and that its index is valid on
  `chat_messages (chat_session_id, sent_at, id)`; it does not pin the latest
  migration version.

Both budget tests use `JdbcStatementRecorder`, a test-only DataSource wrapper
that counts JDBC statements and explicit transactions that executed at least
one statement; autocommit statements count only as statements. Estimated server
statements add two per explicit transaction. Pool
validation, token verification and HTTP serialization are outside the counts.
Testcontainers 2.0.5 negotiates the Docker API with Docker Engine 29 (verified on Docker
Desktop, API 1.52); the former `'-Dapi.version=1.44'` override is no longer needed. Keep
it only when running an older branch that still uses Testcontainers 1.x.

The full regression suite runs in CI: GitHub Actions runs `./mvnw test` on
pull requests and pushes to `master` or `development`. Surefire excludes the
PostgreSQL classes listed above, so CI does not run them; run the affected ones
locally with Docker when a change touches PostgreSQL-specific behavior.

## CI Gates

Pull requests to `development` or `master` run:

- Java 21 baseline check (`scripts/check_java_baseline.py`) and the Bruno variable check.
- Maven tests. The Maven Wrapper distribution download alone is retried up to three
  times; compilation and test failures are not retried.
- Docker Compose config validation.
- Backend Docker image build validation without publishing, plus `java -version`
  inside the built image (must report Java 21).
- Trivy image scan. Pull requests and pushes for `development` fail on fixed
  `CRITICAL` vulnerabilities. Pull requests and pushes for `master` fail on
  fixed `HIGH` or `CRITICAL` vulnerabilities. The scan table is also published
  to the GitHub Actions job summary before the job is failed.
- Dependency review for high-severity dependency changes.
- CodeQL default setup from GitHub code scanning.

Pushes to `development` or `master` run the same validation and then publish
the same Docker image that was validated and scanned to GHCR. Image publishing
does not run for pull requests. Push runs are never cancelled by later pushes, so
each pushed commit gets a complete result; the moving branch tag is updated only
while the commit is still the branch head
([deployment gate](dev-deployment.md#deployment-gate)). A newer push to a pull request
cancels its older run.

## Smoke Checks

The `Smoke check` GitHub Actions workflow is manual and is intended for a
deployed environment. Provide the backend base URL and it checks:

- `GET /actuator/health/readiness`
- `GET /api/ping`

It does not deploy anything and intentionally checks only public operational
endpoints. `/actuator/info` is administrator-only in hosted environments; image
metadata can be inspected manually with a fresh administrator bearer token when
needed.

## Representative FCM Smoke Verification

On July 21, 2026, the backend was manually smoke-tested with the
`local-firebase` profile against a signed optimized Android `localRelease`
installation. Firebase Authentication and Firebase App Check verification
worked, the Android client registered an FCM device token in
`push_device_tokens`, and the visual-review reminder job was triggered through
the local-dev job path.

Firebase accepted provider delivery to currently valid registration tokens, a
representative notification reached the physical Android device, and the
persisted delivery record was `SENT` because at least one provider delivery
succeeded. This representative local smoke does not prove production delivery
rates, Play Integrity behavior, all OEM background modes, retry behavior or any
remote deployment.


## Focused account provisioning quota verification

```bash
./mvnw -Dtest=AccountProvisioningLimiterTest,UserServiceProvisioningRetryTest,UserServiceIntegrationTest,MeControllerIntegrationTest test
./mvnw -Ppostgres-it -Dtest=AccountProvisioningLimiterTest -Dit.test=AccountProvisioningPostgresIT verify
```

The PostgreSQL test crosses real commit boundaries and covers competing UIDs,
same-UID replay across origins, both quotas, rollback, legacy linking,
reactivation, HTTP spoofed forwarding headers, and bounded cleanup. Pure policy
tests use fixed instants immediately before, at and after both deadlines.
On Windows Docker Desktop, point process-local `DOCKER_HOST` at the endpoint
returned by `docker context inspect`; Testcontainers 1.x branches may also need
`-Dapi.version=1.44` against recent engines. This is a local test-process override,
not a production/container configuration change. Do not substitute H2 for these
PostgreSQL transactional and timestamp checks.

Administrative MFA: exact classes `AdminTotpTest`, `FirebaseTokenFilterTest`,
`FirebaseTokenAuthenticationVerifierTest`, `DevAdminToolingControllerExposureDevTest` and
`AdminMfaPostgresIT` exercise TOTP, grant enforcement and committed PostgreSQL state.
The PostgreSQL test requires Docker/Testcontainers; Firebase/App Check verification seams are
mocked only within test configuration. See [manual external checks](admin-auth.md#validation-and-local-testing).

Admin MFA correction regressions extend `AdminMfaPostgresIT` with committed PostgreSQL tests for
short suspension expiry, permanent/repeated bans, multiple grants, expired-grant precedence,
penalty rollback, both user-lock race orders, and deletion/reactivation without grant restoration.
The same class still tests persistent failures while the general rate limiter is disabled.
`FirebaseAppCheckFilterTest` and `RateLimitFilterTest` cover early no-store errors and configurable
network limits; `RateLimitIntegrationTest` checks real-chain overrides and Retry-After.
Run these exact classes plus affected deletion/penalty regressions, never the unrestricted suite.
V49 is already applied and must remain byte-for-byte unchanged; these corrections need no migration.

Focused correction validation (132 tests passed, including 19 real PostgreSQL tests):

```powershell
./mvnw.cmd -DskipTests compile
./mvnw.cmd '-Dapi.version=1.44' '-Dtest=AdminMfaPostgresIT,AdminTotpTest,RateLimitFilterTest,FirebaseAppCheckFilterTest,FirebaseTokenFilterTest,RateLimitIntegrationTest,AccountDeletionRevocationIntegrationTest,AccountDeletionRetentionIntegrationTest,UserDeletionFinalizationIntegrationTest,SafetyPenaltyIntegrationTest,PenaltyAppealControllerIntegrationTest,UserServiceProvisioningRetryTest' test
git diff --check
```

The Docker API override is local to the test process. No remote database was modified, and
no existing migration or Flyway history was changed. This does not exercise separate deployed
backend processes or real Firebase infrastructure; concurrency uses independent transactions
against PostgreSQL. The unrestricted test suite was not run.

## Focused phone verification verification

Phone verification (`phone-verification.md`) mocks every provider interaction; no SMS is
sent and no Firebase connectivity is needed.

```text
./mvnw -Dtest=PhoneVerificationPostgresIT,PhoneVerificationDisabledIntegrationTest,FirebasePhoneProofVerifierTest,TelegramPhoneVerifierTest,PhoneVerificationConfigurationTest,FirebaseTokenFilterTest test
```

`PhoneVerificationPostgresIT` needs Docker (Testcontainers PostgreSQL) and covers the
HTTP contract, exact attempt/proof/recent-authentication boundaries with an injected
clock, replay across attempts, accounts and refreshed tokens, concurrent claims and
completion/removal races, the unique-digest and key-version foreign-key backstops,
account deletion/restoration/finalization and the absence of plaintext numbers or tokens.
`FirebaseTokenFilterTest` covers rejection of phone-authenticated tokens on ordinary,
provisioning and administrative routes and the phone-linked identity policy.

## Shared-contact synthetic PostgreSQL measurements

A local PostgreSQL 16 Docker fixture contained 501 synthetic owners, ten common identifiers and otherwise owner-specific SHA-256 fixture bytes. The evaluated window was one anchor and 50 eligible partners. After VACUUM ANALYZE, three EXPLAIN (ANALYZE, BUFFERS) executions of the repository intersection produced the following results. The primary key index supplied the anchor once and one index-only scan per candidate inside a single SQL statement.

| Identifiers per owner | Total identifier rows | Heap and indexes, bytes | Execution times, ms |
| ---: | ---: | ---: | --- |
| 200 | 100,200 | 18,087,936 | 11.569, 18.075, 16.832 |
| 2,000 | 1,002,000 | 184,713,216 | 46.716, 39.213, 38.926 |

These measurements cover the ranking SQL only. OFF adds zero statements. SHADOW and ACTIVE each add one identical statement per nonempty compatible window. At 2,000 identifiers the measured relation averaged about 369 KB per owner including index overhead. Cache, visibility map, insertion order and production contention affect these figures. Test complete worker latency and pool occupancy on deployment-sized infrastructure before real rollout.

The `bounded PostgreSQL intersection uses the owner index` test in `SharedContactsPostgresIT` builds the 200-entry fixture with synthetic opaque bytes, verifies all 50 results, and runs EXPLAIN on the repository SQL. The 2,000-entry measurement used an isolated container with the same overlap pattern and an empty penalty table. No address-book values were used. Repeat tests on local PostgreSQL 16 with Docker and Java 21:

```powershell
.\mvnw.cmd '-Dapi.version=1.44' '-Dtest=ContactPolicyTest,SharedContactsPostgresIT,MatchmakingServiceRankingTest,MatchmakingProcessorServiceTest,MatchmakingRankingPropertiesTest,WeightedMatchmakingCandidateOrdererTest,AccountDeletionRetentionIntegrationTest,MatchControllerIntegrationTest,RateLimitIntegrationTest,SharedContactsDisabledIntegrationTest,AuthorizationBoundaryIntegrationTest' test
```

The Web parser in `src/chat/contracts.ts` constructs its First Chat model from known fields. The Android client uses `ignoreUnknownKeys = true` in `AppContainer.kt`. Both can ignore the additive range. Live provider authorization, browser picker behavior, native permissions and dismissible display belong to client validation.

### Verified phone benefits

Run `PhoneVerificationPostgresIT` with Docker for association replacement/removal, participant badge privacy, batched JDBC reads and concurrent final Match admission. Run `EngagementCapacityPolicyTest` for score and ceiling cases. `HomeQueryCountIntegrationTest`, `RequestStatementBudgetPostgresIT` and `StartupReadsPostgresIT` cover shared-default statement budgets. Hosted DEV acceptance requires the configured Firebase test-number flow.

Verified-phone preference regression coverage runs in `MatchmakingServiceRankingTest`,
`PhoneVerificationDisabledIntegrationTest` and `PhoneVerificationPostgresIT`. The PostgreSQL
window test measures statements across 100 candidate IDs before and after opt-in, removal and
verification. With 100 candidate IDs, PostgreSQL executes one ranking query when everyone opts out
and two when a preference is enabled. The service test holds Gumbel draws constant and follows claim fallback in each mode.
