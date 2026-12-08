# DEV Deployment Runbook

The current shared DEV backend runs on **Railway**. It uses Aiven PostgreSQL,
Cloudflare R2 for application media, and Firebase (Authentication, App Check
and Cloud Messaging). The DEV Web client is served by Cloudflare Pages.

This runbook separates three kinds of statements:

- **Confirmed runtime facts:** verified by the developer against the live
  environment, independently of this repository.
- **Configuration requirements:** what the backend needs, taken from
  repository sources (`application*.yml`, `Dockerfile`, workflows and the
  canonical docs linked below).
- **Unverified settings:** platform settings that live outside this repository
  and have not been checked. Do not report them as verified.

The AWS EC2/SSM path in [aws-dev-deployment.md](aws-dev-deployment.md) is an
alternative manual runbook, not the current DEV deployment.

## Confirmed runtime facts

Verified by the developer in December 2026:

| Fact | Value |
| --- | --- |
| DEV backend platform and last deployment status | Railway, `SUCCESS` |
| Source branch | `development` |
| Deployed source SHA | `b7c359d451c33ce1c2c2348cf9185dd7498cd381` |
| Public backend origin | `https://reals-backend-dev.up.railway.app` |
| Web DEV origin | `https://reals-web.pages.dev` (Cloudflare Pages) |
| Providers in use | Railway, Aiven PostgreSQL, Cloudflare R2, Cloudflare Pages, Firebase |

Earlier Railway DEV service metadata, recorded in
[security technical debt](security-technical-debt.md#9-rate-limiting-behind-trusted-reverse-proxies),
showed one replica in SFO, a Railway-managed HTTP networking domain on port
8080 and zero public TCP proxies. That observation has not been rechecked for
this runbook.

## Current shape

```text
GitHub development branch
  -> Railway DEV service (backend container, SPRING_PROFILES_ACTIVE=dev)
       -> Aiven PostgreSQL (Flyway migrations at startup)
       -> Cloudflare R2 (private bucket, presigned reads)
       -> Firebase Admin SDK (ID tokens, App Check, FCM, account deletion)
       -> Sightengine only during explicit smoke runs

Cloudflare Pages (https://reals-web.pages.dev)
  -> browser calls https://reals-backend-dev.up.railway.app/api/** (CORS)
Android dev flavor
  -> same backend origin
```

Local Docker Compose keeps PostgreSQL and MinIO on the developer machine only.
Do not point shared DEV at developer-machine services.

## Build and release

Repository facts:

- The repository has no Railway configuration file (`railway.toml`,
  `railway.json`) and no Nixpacks configuration. The root `Dockerfile` builds
  the JAR with Maven and runs `java -jar /app/app.jar` as the non-root `reals`
  user on Java 21, exposing 8080.
- `server.port` is `${PORT:8080}`, so a platform-provided `PORT` is honored.
  `server.forward-headers-strategy` is `none`.
- The `CI` workflow runs on pull requests and pushes to `development` and
  `master`. Pushes publish validated images to GHCR as
  `ghcr.io/gtestino92/reals-backend:sha-<short-sha>` plus the moving
  `development`, `master` and `latest` tags.
- The `Dockerfile` defaults `IMAGE_REVISION` to `unknown` unless the build
  passes it. CI passes the full SHA.

Unverified (Railway service settings):

- Whether Railway builds the root `Dockerfile` from the GitHub source or
  deploys a GHCR image. *Inferred:* the deployment reports a source branch and
  SHA, which suggests a source build from `development`.
- Whether deploys trigger automatically on every push to `development`, wait
  for CI, or are started manually; watch paths; healthcheck path; restart
  policy; replica count; region; CPU and memory limits.
- Whether `/actuator/info` on Railway reports the real revision. A source build
  without the build argument would report `unknown`. Use the Railway deployment
  record as the revision evidence in that case.

Release procedure:

1. Merge the reviewed change into `development` and wait for `CI` to pass.
2. Confirm in Railway that the DEV deployment for the expected `development`
   SHA reaches `SUCCESS`.
3. Run the [runtime checks](#runtime-checks).
4. Record the deployed SHA and check results.

Rollback: redeploy an earlier known-good deployment from Railway. Flyway
migrations are forward-only and run at startup. If the failed revision applied
an incompatible migration, an application rollback can also require a database
restore or a forward fix. The Aiven backup and point-in-time-recovery settings
are unverified; confirm them before relying on a restore.

## Runtime configuration

Configure everything as Railway service variables. Secrets are runtime secrets:
never commit them or paste them into repository files, Bruno requests or
shared logs. The [configuration reference](configuration.md) is the complete
variable list. All values below are placeholders.

### Profile

```dotenv
SPRING_PROFILES_ACTIVE=dev
```

Exactly one execution profile must be active. The auxiliary
`dev-legal-fixtures` profile (`dev,dev-legal-fixtures`) enables the DEV legal
fixture catalog; see the
[legal fixture catalog](../legal-documents/README.md). The `dev` profile uses
Firebase authentication, Flyway, Hibernate `validate`, S3-compatible storage
and automatic schedulers. ShedLock coordinates scheduled jobs across
instances.

### PostgreSQL (Aiven)

```dotenv
DATABASE_URL=jdbc:postgresql://<aiven-host>:<port>/<database>?sslmode=require
DATABASE_USERNAME=<database-user>
DATABASE_PASSWORD=<database-password>
```

- Flyway applies migrations at startup. `spring.jpa.hibernate.ddl-auto` is
  `validate`, so schema drift fails startup instead of mutating the database.
- `application-dev.yml` sets Hikari connection and validation timeouts,
  `max-lifetime` and `keepalive-time`. The pool size uses the Spring Boot
  default. Keep it within the Aiven plan's connection limit.
- Aiven requires TLS. `sslmode=require` encrypts without verifying the server
  certificate; `verify-full` also requires the Aiven CA to be available to the
  JVM. The `sslmode` actually configured is unverified.

### Application media storage (Cloudflare R2)

Use the R2 configuration from
[storage-r2-configuration.md](storage-r2-configuration.md#option-a-cloudflare-r2):

```dotenv
STORAGE_S3_CREDENTIALS_MODE=STATIC
STORAGE_S3_ENDPOINT=https://<cloudflare-account-id>.r2.cloudflarestorage.com
STORAGE_S3_PRESIGNED_URL_ENDPOINT=https://<cloudflare-account-id>.r2.cloudflarestorage.com
STORAGE_S3_REGION=auto
STORAGE_S3_BUCKET=<dev-r2-bucket-name>
STORAGE_S3_ACCESS_KEY_ID=<r2-access-key-id>
STORAGE_S3_SECRET_ACCESS_KEY=<r2-secret-access-key>
STORAGE_S3_PATH_STYLE_ACCESS_ENABLED=true
STORAGE_S3_READ_URL_MODE=PRESIGNED
```

- The bucket stays private. One bucket stores profile photos
  (`users/<userId>/profile-photos/...`) and chat audio
  (`chats/<chatId>/messages/...`).
- The presigned endpoint must be reachable by Android and by browsers on the
  Web DEV origin.
- `STORAGE_S3_BUCKET` is canonical; `S3_PROFILE_PHOTOS_BUCKET` is a deprecated
  fallback. Changing the bucket does not move existing objects.
- New uploads persist `Cache-Control: no-store`. Existing objects need the
  separately approved
  [operator procedure](storage-r2-configuration.md#rollout-and-existing-objects).
  Hosted R2 delivery behavior is unverified.

### Firebase

Provide Admin credentials through exactly one runtime secret source:

```dotenv
FIREBASE_SERVICE_ACCOUNT_PATH=/mounted/secret/firebase-service-account.json
FIREBASE_SERVICE_ACCOUNT_JSON=<raw service account json>
FIREBASE_SERVICE_ACCOUNT_BASE64=<base64 encoded service account json>
```

If none is set, the app falls back to Google Application Default Credentials.
`FIREBASE_WEB_API_KEY` must belong to the same Firebase project for password
reset (see [password reset diagnostics](configuration.md#password-reset-diagnostics)).
The `dev` profile defaults App Check to `DISABLED`.

App Check rollout:

1. Register the Android dev app and the DEV Web app for App Check in Firebase.
2. Configure `FIREBASE_PROJECT_NUMBER` and `FIREBASE_APP_CHECK_ALLOWED_APP_IDS`
   with every allowed client app ID.
3. Set `FIREBASE_APP_CHECK_MODE=MONITOR` and deploy.
4. Confirm clients send `X-Firebase-AppCheck: <token>` on API requests.
5. Inspect logs and `reals.app_check.requests` outcomes.
6. Set `FIREBASE_APP_CHECK_MODE=ENFORCED` only after DEV traffic is clean.

Administrative access additionally requires a verified App Check token; see
[Railway Dev remote tooling](#railway-dev-remote-tooling) and
[administrative authentication](admin-auth.md).

### Browser access (Cloudflare Pages)

```dotenv
REALS_CORS_ALLOWED_ORIGINS=https://reals-web.pages.dev
```

CORS applies to `/api/**` without credentials. Wildcards, paths and HTTP
origins fail startup. CORS does not replace authentication, App Check or
authorization. See [browser API access](configuration.md#browser-api-access).
Web build and hosting settings are owned by the Web repository
(`reals-web` `docs/deployment.md`).

### Photo moderation (Sightengine smoke only)

Profile-photo moderation defaults to the no-op compatibility provider in DEV.
Normal DEV deployments do not call Sightengine. For an explicit real-provider
smoke run before production, configure:

```dotenv
PROFILE_PHOTO_MODERATION_PROVIDER=sightengine
SIGHTENGINE_API_USER=<dev-sightengine-api-user>
SIGHTENGINE_API_SECRET=<dev-sightengine-api-secret>
PROFILE_PHOTO_SIGHTENGINE_ENDPOINT=https://api.sightengine.com/1.0/check.json
```

Startup fails if the provider is explicitly selected without nonblank
credentials, a valid absolute HTTPS endpoint or positive timeouts. The smoke
must use normal profile-photo upload/replacement endpoints; do not add
provider-only debug endpoints for this purpose.

### Matchmaking defaults

DEV is the staged validation path for the implemented probabilistic weighted
ranking. DEV defaults `matchmaking.ranking.mode=PROBABILISTIC_WEIGHTED`,
`user-reliability.enabled=true` and
`matchmaking.ranking.affinity.mode=ACTIVE`; affinity modifies candidate weights
within its bounded adjustment but is never a hard eligibility filter. No ML
model is involved. Roll back with `MATCHMAKING_RANKING_AFFINITY_MODE=OFF`,
`MATCHMAKING_RANKING_MODE=LEGACY_EARLY_ACCEPT` and
`USER_RELIABILITY_ENABLED=false`; disable affinity before or together with
switching ranking back to legacy.

### Provider isolation

DEV uses a Firebase project, Admin credential, App Check registrations, FCM
sender and Android `dev` app separate from production, a separate DEV bucket
or at least an isolated DEV prefix, and never production media or data. The
full requirements are in the
[DEV smoke checklist](dev-smoke-checklist.md#provider-isolation).

## Railway DEV client IP

Railway public HTTP networking supplies `X-Real-IP`. The backend uses the
direct socket peer unless `TRUSTED_CLIENT_IP_PROXIES` explicitly lists its
proxy address. Before setting it, verify the effective socket peers are stable
and reserved for the ingress and that the ingress overwrites incoming copies of
`X-Real-IP`. Keep the allowlist empty if this cannot be verified. Keep
`server.forward-headers-strategy=none`. See the
[hosted ingress verification procedure](security-mvp.md#client-ip-verification-gap-and-activation-prerequisite).

## Railway Dev remote tooling

Use `https://reals-backend-dev.up.railway.app` as the Bruno base URL. Configure
the following in the Railway Dev service before running the tooling.

```dotenv
SPRING_PROFILES_ACTIVE=dev
DEV_REMOTE_TOOLING_ENABLED=true
DEV_REMOTE_TOOLING_PASSWORD_AUTH_ENABLED=true
BACKOFFICE_ADMIN_UIDS=<Firebase admin UID>
BACKOFFICE_ADMIN_EMAILS=<verified admin email>
BACKOFFICE_ALLOWED_WEB_APP_IDS=<Firebase Web App ID>
ADMIN_MFA_TOTP_SECRET=<existing Base32 TOTP secret>
ADMIN_MFA_SECRET_VERSION=<secret version>
FIREBASE_PROJECT_NUMBER=<numeric Firebase project number>
FIREBASE_APP_CHECK_ALLOWED_APP_IDS=<Firebase Web App ID plus existing allowed app IDs>
FIREBASE_APP_CHECK_MODE=MONITOR
```

- Keep any existing `ENFORCED` setting. Either `MONITOR` or `ENFORCED`
  verifies an explicitly supplied token for admin tooling. `DISABLED` cannot
  establish an administrative identity. The App Check allowlist is
  comma-separated. Include the same Dev Web App ID in both allowlists and
  retain existing allowed client app IDs.
- For password tooling confirm Email/Password is enabled and the password provider is linked to the existing Firebase UID in the same project,
  the email is verified and the backend user is active and unrestricted.
  Use the existing TOTP factor and protect its secret and version in Railway.
- For Bruno debug exchange, use an already registered debug secret for the
  allowlisted Web app. Store it and the existing administrator password as local
  Bruno Secret inputs. Send 00b, 00 (password sign-in), 06 (TOTP), then 60
  (read-only fixture check). Both tooling flags default to false. Password grants
  are restricted to DEV tooling. Production and backoffice retain Google authentication.
- After rollout, follow the
  [Bruno request order](../bruno/16%20-%20AWS%20Dev%20Tooling/README.md#request-order).
  Verify read-only administrative status first and use Dev fixtures for job
  checks. Hosted tooling responses are `no-store`. Invocations log the
  verified internal actor ID, HTTP method and route template.
- The default flag is false. Missing admin identity allowlists, MFA
  configuration or verified App Check prevent privileged execution.
  Production denies the tooling even when the flag is true.

The Bruno folder keeps its historical name `16 - AWS Dev Tooling`; it targets
the Railway DEV backend.

## Runtime checks

Public deployment validation checks only:

```http
GET https://reals-backend-dev.up.railway.app/actuator/health/readiness
GET https://reals-backend-dev.up.railway.app/api/ping
```

Expected responses:

```json
{"status":"UP"}
```

```json
{"status":"ok"}
```

The manual `Smoke check` GitHub Actions workflow runs the same two checks; pass
`https://reals-backend-dev.up.railway.app` as `base_url`.

`/actuator/info` and `/actuator/metrics/**` are administrator-protected in
hosted environments. Inspect `/actuator/info` manually with a fresh
administrator bearer token only when needed.

After startup, the safe runtime summary log line lists the execution profile,
moderation provider, App Check mode, rate-limit flag, push provider, storage
provider, credential mode, read URL mode and ranking modes. It contains no
secrets.

Run the full external-provider checklist in
[dev-smoke-checklist.md](dev-smoke-checklist.md) before using DEV results as
production-readiness evidence.

## Unverified settings

Check these in the provider consoles before relying on them. None is
established by this repository:

- **Railway:** build source and builder, deploy trigger, healthcheck path,
  restart policy, replicas, region, CPU/memory limits, JVM options, the
  current variable values, and whether secret variables are sealed.
  Earlier memory and Hikari pool tuning (maximum 5 / minimum idle 1) is
  recorded as a historical observation in
  [production debt](technical-debt-prod.md#runtime-resource-and-cost-measurements);
  whether it is applied today is unverified.
- **Trusted client IP:** `TRUSTED_CLIENT_IP_PROXIES` should stay empty until the
  [ingress verification](security-mvp.md#client-ip-verification-gap-and-activation-prerequisite)
  is complete. The dedicated password-reset limit and persistent provisioning
  quotas stay disabled for the same reason.
- **Aiven PostgreSQL:** plan and region, connection limit, `sslmode`, network
  allowlist, backup retention and point-in-time recovery, and a tested restore.
- **Cloudflare R2:** bucket name and privacy, token scope, lifecycle rules,
  delivery headers and the existing-object `no-store` backfill.
- **Cloudflare Pages:** branch mapping, build variables and deployed response
  headers. These are owned by the Web repository.
- **Firebase:** that DEV uses projects and app registrations separate from
  production, the current App Check mode, and real ID-token revocation behavior.
- **Observability:** log retention, metrics export and alerting. The repository
  configures none.

## AWS alternative

[aws-dev-deployment.md](aws-dev-deployment.md) documents a manual AWS dev path
(GitHub OIDC, SSM Run Command, EC2 Docker container, Nginx, RDS, Amazon S3).
The `Deploy AWS Dev` and `Deploy AWS Prod` workflows run only on manual
`workflow_dispatch`, and `CI` still validates and tests `ops/aws/*.sh`. They are
kept as an alternative, not the current DEV path. For native Amazon S3 storage
settings, see [configuration](configuration.md#placeholder-reference).
