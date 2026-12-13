# Independent phone number verification (PHONE-01-B)

Status: implemented in Backend and Web (PHONE-01-W), **disabled by default, DEV-only**.
Production refuses to start with it enabled. Hosted DEV functional acceptance with Firebase
test numbers was recorded on 2026-12-12 (section 10). Native Android implementation is deferred.

Phone verification accepts a Firebase phone sign-in or a verified Telegram account-associated number. It is **not** an authentication method, identity
verification, KYC or biometric check, and remains optional throughout matchmaking. Both participants must currently be verified for either saved preference to contribute.
Unlinking suspends the saved preference. Reverification restores it and replacement preserves it.
Owner status and completion report `verifiedPhoneRankingBenefitAvailable` when phone verification
is available and verified-phone ranking is ACTIVE, independently of owner status and preference. Badge and capacity settings are independent.

Canonical contract: `commons/api.md#phone-number-verification` and `commons/openapi.yaml`.
Configuration: `configuration.md#phone-verification`.

## 1. Product rules

- Optional. Registration, sign-in and provisioning are unchanged.
- One verified number per account; one account per number (PostgreSQL `UNIQUE`).
- No periodic reverification and no automatic expiry of a verification.
- Users can replace the number (requires successful verification of the new number) or
  remove it. Replacing or removing an existing association requires recent primary
  authentication. A failed replacement never touches the existing association.
- A number held by another account is never transferred. The conflict
  (`PHONE_NUMBER_ALREADY_ASSOCIATED`) is reported only after acceptable provider evidence and
  never names the other account.
- Reversible account deletion keeps the number reserved; restoration keeps it;
  finalized deletion releases it.
- Firebase supports Argentina (`AR`) by default through its configurable SMS country list. Telegram accepts valid international numbers with a geographic region.
- The owner controls the association. Authorized partner summaries and visual profiles can expose a single possession badge, `phoneVerified`. The verification evidence stays private.
- DEV can independently enable the public badge and one additional active Match slot. Both derive from the current association under the configured HMAC key version. Successful replacement preserves both benefits. Removal affects subsequent reads and admissions immediately after commit.
- Final admission reads both participants in one batch after locking their account rows. Association writes take the owner's account lock first. A cap reduction preserves existing engagements and blocks new admission while the active count is at or above the new cap.

Residual limitation — **recycled numbers**: carriers reassign numbers. If a previous
owner keeps a verified association, the new holder of the number gets
`PHONE_NUMBER_ALREADY_ASSOCIATED` and has no self-service recourse; the association stays
until the previous owner removes it or finalizes account deletion. There is no automatic
reassignment, periodic reverification or ownership-dispute workflow. Support handling of
such cases is a manual, out-of-band decision.

## 2. Architecture

| Component | Responsibility |
| --- | --- |
| `PhoneVerificationController` | Owner-only HTTP surface under `/api/me/phone-verification`; bounded strict JSON bodies; `Cache-Control: no-store` |
| `PhoneVerificationService` | Provider-independent rules: attempts, quotas, freshness, replay, ownership, recent authentication |
| `PhoneProofVerifier` (interface) | Provider boundary: turns a proof into a `VerifiedPhonePossession` outside any transaction |
| `FirebasePhoneProofVerifier` | Firebase implementation (profiles `local-firebase`, `dev`, `prod`) |
| `TelegramPhoneVerifier` | Authorization, attempt bindings, code exchange, RS256 and claim validation (profiles `local-firebase`, `dev`) |
| `PhoneNumberPolicy` | libphonenumber normalization (shared `ContactPhoneNormalizer`), supported regions, digest (shared `ContactPseudonymizer`) |
| `PhoneVerificationRepository` | JDBC persistence (`V53__phone_verification.sql`) |
| `PhoneVerificationConfiguration` | Startup guardrails |

Telegram provider HTTP responses are limited to 64 KiB on the wire. Successful
responses support absent/identity encoding and a single gzip encoding; decoded
content is also limited to 64 KiB (including concatenated gzip members). Invalid
gzip data, unsupported or stacked encodings and either size overflow fail closed
as provider unavailable. Non-200 bodies remain wire-bounded and are not decoded
or interpreted. The existing five-second response wait includes decoding, and
signature and claim validation are unchanged. Diagnostics omit response bodies,
tokens, numbers and credentials.

Firebase and Telegram use separate proof verifiers. Both return a normalized evidence model containing the provider number, replay key, transient subject and provider-specific time. Firebase uses actual phone authentication time. Telegram uses issuance time and token expiry with an attempt-bound nonce.

## 3. Authentication isolation (security boundary)

Reals uses one Firebase project (`reals-backend-firebase`, Spark plan, no Identity
Platform, no tenants). Primary Reals identities and auxiliary phone identities share the
same Firebase user directory. The boundary is enforced by the backend, not by Web UI.

**Primary authentication is unchanged.** Every phone-verification request carries the
ordinary `Authorization: Bearer <primary Firebase ID token>` and App Check header, and
passes `FirebaseTokenFilter` like any `/api/**` request: active non-deleted account,
effective-ban enforcement, `AuthOriginPolicy`. The ordinary provider allowlist remains
`password` and `google.com`. `UserAuthOrigin` has no PHONE value.

**The phone token is evidence only.** It travels exclusively in the completion request
body (`idToken`) and is validated by `FirebasePhoneProofVerifier`, never by the ordinary
verifier.

Guarantees (tested in `FirebaseTokenFilterTest`):

| A phone-authenticated token (`sign_in_provider = phone`) cannot… | Mechanism |
| --- | --- |
| access ordinary endpoints, including the phone-verification endpoints | `FirebaseSignInProvider.fromToken` returns null → `401 UNSUPPORTED_AUTH_PROVIDER` |
| provision a Reals account | same; `/api/me/provision` is behind the filter |
| authenticate as an existing Reals user (phone linked to a primary UID) | same: rejected before the user lookup is used |
| access administrative endpoints or obtain grants | same, on `verifyAdministrative` |
| replace the primary identity | no endpoint changes `users.firebase_uid` from a proof |

Shared-directory risks and the fail-closed policy (claims-only checks, no extra network
call on ordinary requests):

- **Any token listing a linked phone identity is rejected on every route**
  (`401 AUTH_METHOD_NOT_ALLOWED`), whatever its sign-in provider and whether or not it maps
  to a Reals user: ordinary, provisioning, deleted-account recovery, phone-verification and
  administrative paths. The check reads `firebase.identities` from the already verified
  token, before the account lookup.
  - Auxiliary account that later acquired a password or Google credential (direct Firebase
    SDK/REST `linkWithCredential`): can never provision or authenticate.
  - Existing primary user who linked a phone (not offered by Reals clients): locked out of
    Reals until the phone is unlinked in Firebase. Phone sign-ins to that UID are rejected
    as well, and the UID is rejected as proof (`PHONE_PROOF_IDENTITY_REJECTED`). Because
    Firebase allows one account per number, that number cannot be verified by anyone until
    it is unlinked.
  - Administrative eligibility additionally re-checks the claim (defense in depth).
- **Identities without a linked phone** authenticate exactly as before with password or
  Google.
- **Proof checks the current account state**: the verifier calls `getUser(uid)` at
  submission and requires an enabled account whose only provider is `phone`, with no email
  and the same phone number. Credentials linked after token issuance therefore fail.
- The backend never deletes, unlinks or modifies Firebase identities based on a
  client-supplied UID.

Performance: ordinary requests gain only in-memory claim reads. Admin SDK calls added by
this feature happen only on proof submission (`verifyIdToken(checkRevoked=true)` plus one
`getUser`).

Claims-only checks cannot establish historical provider membership. `firebase.identities`
describes the account when the token was issued, nothing earlier. A Firebase user can link,
change or unlink credentials through Firebase's public client APIs at any time. An auxiliary
phone account that links a password and then unlinks its phone, or a primary account that
unlinks a previously linked phone, presents tokens indistinguishable from an ordinary
password or Google identity, and this policy no longer recognizes it. In particular, an
auxiliary account converted that way could provision a new, separate Reals account (it
still cannot take over an existing one: identity is the Firebase UID). The backend does not
keep a history of auxiliary UIDs, does not query Firebase on the ordinary hot path and never
deletes or modifies Firebase accounts to close this gap. This is a production activation
blocker (section 8).

Remaining limitations of sharing one project (no tenant or project isolation):

- Auxiliary phone accounts are ordinary users of the same project; they appear in the
  Firebase console, consume quota and can be manipulated through the public Firebase
  client APIs (link, unlink, update profile, delete). The backend detects the relevant
  states at use time but cannot prevent them.
- A primary user can link a phone number to their primary account, which blocks that
  number for verification.
- Firebase project-level settings (enabled providers, SMS region policy, quotas, test
  numbers) apply to primary and auxiliary sign-ins alike. Enabling the phone provider makes
  phone sign-in technically available for the whole project; the backend refuses such
  tokens as credentials. **Disabling the backend feature (`PHONE_VERIFICATION_ENABLED=false`)
  does not disable the project-wide Firebase Phone provider**: clients can still create
  phone accounts and trigger SMS directly against Firebase until the provider is disabled in
  the Firebase console.
- Full isolation would require a separate Firebase project or Identity Platform tenant.
  It is not claimed.

## 4. Verification protocol

1. `POST /attempts {phoneNumber}` with primary authentication. The backend checks the
   feature flag, account eligibility under the user-row lock, effective bans, key-version
   compatibility, supported country, and recent authentication when replacing. It compares the normalized
   number's HMAC with the owner's association. A match returns 409 without changing the
   association, verification time, attempts or daily attempt usage. For a different number,
   it checks the rolling per-account quota. It supersedes any open attempt and creates a new one
   (`expiresAt = now + attemptTtl`). The response returns the normalized E.164 number to
   pass to Firebase.
2. Web runs Firebase Phone Auth on a **secondary, in-memory Firebase app/Auth instance**.
3. Firebase verifies the OTP and issues an ID token for the auxiliary phone account.
4. `POST /attempts/{attemptId}/completion {idToken}` with primary authentication.
5. Backend validation, provider part (no transaction): JWT shape and length; signature,
   project, issuer, audience, expiry and revocation (`verifyIdToken(token, true)`);
   `sign_in_provider = phone`; no tenant; `identities == {phone}`; no email; E.164
   `phone_number`; integer `auth_time`; current account phone-only, enabled, same number.
6. Backend validation, domain part, in one transaction under the user-row lock then the
   attempt-row lock; `now` is read only after both locks are held: account active and not banned; attempt owned, open, current key
   version and `now < expiresAt`; key state compatible; proof fresh
   (`auth_time <= now + proofClockSkew` and `now < auth_time + proofMaxAge`); proof not
   older than the attempt (`auth_time >= floorToSecond(created_at) - proofClockSkew`); the number
   derived **from the token** normalizes, is supported and its digest equals the attempt's
   digest; provider subject is not a Reals primary identity; recent primary authentication
   if an association exists; the number is not owned by another account; the
   authentication event was not consumed. Then: record the event, replace the
   association, close the attempt as `COMPLETED`.
7. Web signs out and discards the secondary Auth instance.

The number is always derived from the verified token; the client-supplied number only
selects the attempt digest that the token must match.

### Time boundaries

All comparisons use the backend clock, read **after** the user-row lock (and, on
completion, the attempt-row lock) is acquired, so a request that waited for a lock is
judged, stamped and quota-counted at the moment it decides. The same reading drives
attempt expiry, proof freshness and the attempt-relative check, recent primary
authentication, the rolling quota, effective-ban evaluation and every persisted timestamp
(`created_at`, `expires_at`, `verified_at`, `closed_at`). The unlocked completion precheck
only avoids provider calls; it never decides. "Allowed while `now < deadline`; expired at
equality."

| Rule | Default | Boundary |
| --- | --- | --- |
| Attempt lifetime | 10 min | usable while `now < created_at + attemptTtl` |
| Provider proof freshness | 5 min | fresh while `now < auth_time + proofMaxAge`; also requires `auth_time <= now + 60 s` |
| Proof not older than attempt | 60 s skew + seconds precision | accepted while `auth_time >= floorToSecond(created_at) − proofClockSkew`; equality accepted |
| Recent primary authentication | 5 min | recent while `now < primary auth_time + recentAuthenticationMaxAge` |
| Rolling attempt quota | 10 per 24 h | counts attempts with `created_at > now − 24 h`; a timestamp exactly 24 h old has expired |
| Replay record retention | `auth_time + proofMaxAge + 10 min` | deleted when `retain_until <= now` |

Firebase `auth_time` has one-second precision and is truncated, so the real authentication
happened up to one second after `auth_time`; using `auth_time` makes freshness slightly
stricter, never looser. Freshness uses `auth_time`, not `iat`: a refreshed token from an
old phone sign-in has a new `iat` but the old `auth_time` and is `PHONE_PROOF_STALE`.
The attempt-relative rule rejects a phone sign-in completed materially before the attempt
was created, even when it is still within the 5-minute freshness window
(`PHONE_PROOF_STALE`). Firebase floors `auth_time` to whole seconds, so a sign-in at or after
`created_at` always satisfies `auth_time >= floorToSecond(created_at)`; `proofClockSkew`
(default 60 s) additionally tolerates a provider clock behind the backend clock. A sign-in
up to that tolerance before the attempt is therefore accepted. Primary recent authentication also uses `auth_time`; clients must reauthenticate
(`reauthenticateWithCredential` / `reauthenticateWithPopup`), not refresh the token.

### Replay protection versus challenge binding

The replay key is `SHA-256("firebase-phone|" + uid + "|" + auth_time)`: one Firebase phone
sign-in, including every token refreshed from it. `phone_verification_proof_events` stores
it with a primary key, so an event is consumed at most once across attempts, accounts,
unlinking and replacement, for as long as it could otherwise be accepted (freshness window
plus a 10-minute inter-instance clock margin). Two distinct sign-ins of one auxiliary
account within the same second share a key; the second is rejected (fail-closed).

This is **replay protection, not cryptographic challenge binding**. The attempt-relative
`auth_time` rule is a temporal consistency check, not a binding either. A standard Firebase ID
token does not contain the Reals attempt identifier. A stolen, previously unused phone
token can be submitted by whoever holds it, within its freshness window, for an attempt
started by an authenticated Reals account for the same number, provided that sign-in happened
no earlier than the attempt's creation minus the skew tolerance. Mitigations: short
freshness and attempt windows, attempts owned by the authenticated account, required match
between attempted and verified number, App Check on every request, the token travelling
only in a TLS request body, and Web keeping the secondary session in memory and discarding
it immediately.

### Telegram verification (DEV / local-firebase)

Telegram evidence is the signed verified number associated with a Telegram account. Current SIM possession is unnecessary. The same number digest, badge, capacity, ranking, replacement, removal and account-deletion rules apply to both providers.

V56 allows a null attempt digest only for Telegram. Start with `{}` to verify the number from the signed account claim. A supplied number remains strictly bound to its normalized digest. Completing a numberless attempt for the current number consumes the replay event and attempt while preserving the original verification time and provider. Both start forms use the same quota and owner lock.

Only verified Telegram evidence supplies the known-mobile context for Argentina. The service validates the original international digits with libphonenumber. For a valid AR number missing the mobile 9, it tries the international mobile form and requires a valid MOBILE result with exactly the same remaining digits. Other countries receive no prefix correction. Contact import, Firebase proof normalization and client-entered numbers keep their existing rules. The observed Settings display does not establish the signed claim's shape.

V55 backfills attempt provider as FIREBASE and permits TELEGRAM associations. A Telegram start returns a server-built authorization URL requesting only `openid phone`. The server derives state, nonce and the PKCE S256 verifier independently from a dedicated key, owner and random attempt ID. Rotating this key invalidates outstanding callbacks. Never record the URL, callback query, tokens or provider subject in logs.

Completion validates state and commits one exchange reservation under the owner and attempt locks. A failed or ambiguous exchange consumes that reservation. Refresh status and start a new attempt after reauthentication if needed. No association changes until the final transaction. Superseding, removal and deletion can close a reserved attempt while the server calls the provider. Finalization takes both locks again and checks the attempt, account, key version, primary authentication, signed number and time limits before committing.

Telegram RS256 evidence requires the fixed issuer, exact client audience, subject, matching nonce, expiry and literal boolean verified flag. Signed digits are normalized as international input. Token issuance time must be at least the creation second minus 30 seconds and at most now plus 30 seconds. When present, `nbf` must be an integral Unix timestamp in seconds within the same supported range as `iat` and `exp`, and must be at most now plus 30 seconds (inclusive). Expiry, maximum proof age and attempt expiry reject at equality. Firebase continues to validate actual authentication time.

For a coordinated DEV activation, configure the OIDC credentials, dedicated binding key and exact registered redirect from the configuration reference. Candidate hosted URI is `https://reals-web.pages.dev/phone-verification/telegram/callback`. Keep Telegram disabled until the reviewed Web callback and Backend revisions are compatible and deployed. Production requires separate review, provider/privacy assessment and end-to-end QA.

## 5. Persistence and privacy

Persistence after V53 and V55:

| Table | Content |
| --- | --- |
| `phone_verifications` | `user_id` (PK, FK users), `phone_digest` (32 bytes, `UNIQUE`), `key_version` (FK key state), `provider` (`FIREBASE` or `TELEGRAM`), `region_code`, `last_digits` (2 chars), `verified_at` |
| `phone_verification_attempts` | `id`, `user_id`, `provider`, `exchange_reserved`, `open_owner_id` (`UNIQUE`, equals `user_id` while open), `phone_digest`, `key_version`, `created_at`, `expires_at`, `closed_at`, `outcome` (`COMPLETED`, `SUPERSEDED`, `REMOVED`, `ACCOUNT_DELETED`) |
| `phone_verification_proof_events` | `event_digest` (PK), `retain_until` |
| `phone_verification_key_state` | single row (`id = 1`) with the HMAC key version all associations use |

`phone_digest = HMAC-SHA256(shared-contacts key, keyVersion + ":" + E.164)`, identical to
the shared-contact identifier, so future contact exclusion can compare verified numbers
with imported contacts without plaintext. Not stored: plaintext or reversible numbers,
OTPs, ID tokens, refresh tokens, Firebase UIDs. `last_digits` (two digits) and
`region_code` are stored for the owner UI only; they narrow a brute-force search over the
digest by a factor of 100 if the HMAC key leaks, and are never returned to other users.
Logs never contain numbers, digests, tokens, UIDs or provider error payloads; constraint
violations are mapped without logging because PostgreSQL details can include key values.

### HMAC key rotation

A `UNIQUE (key_version, phone_digest)` would not prevent one number from being associated
twice under two key versions. Instead, `phone_digest` is globally `UNIQUE` and every
association references the single key-state row, so **two key versions can never coexist**
in `phone_verifications`:

- The key-state row is created on first successful verification with the configured
  `shared-contacts.key-version`.
- Start, completion and status fail closed (`503 PHONE_VERIFICATION_UNAVAILABLE`,
  `available=false`) while the stored version differs from the configured one.
- The foreign key rejects an association under another version even if application checks
  are bypassed or two backend versions run concurrently; updating the stored version is
  rejected while associations reference it.

Digests cannot be recomputed under a new key without plaintext, which is not retained.
Rotating `shared-contacts` key material therefore requires an explicit, drained operator
procedure, executed together with the shared-contact rotation in
`configuration.md#shared-contact-rollout-and-key-rotation`:

1. Stop or disable phone verification on every instance (`PHONE_VERIFICATION_ENABLED=false`).
2. In one transaction: `DELETE FROM phone_verifications; DELETE FROM phone_verification_attempts; DELETE FROM phone_verification_key_state;`
   (proof events may stay). This explicitly releases every association; users must verify
   again. No duplicate ownership is possible because no association survives.
3. Deploy the new key material and higher key version everywhere, then re-enable.

Associations are never silently released and never duplicated during a rotation. Retaining
old keys or another stable identifier for online rotation is out of scope.

## 6. Account lifecycle and concurrency

| Event | Effect |
| --- | --- |
| Deletion requested (`UserService.deleteUser`, under the user-row lock) | open attempts closed (`ACCOUNT_DELETED`); association kept (number reserved) |
| Restoration (`reactivateUser`) | association unchanged |
| Deletion finalized (`finalizeAccountDeletionUnderLock`) | association and attempt history deleted (number released) |
| Deleted or banned account | cannot start or complete (filter, then `lockActiveUserOrThrow` and effective-ban check under the lock) |

Lock order on every write path: `users` row (`findAllByIdForUpdate`), then the attempt row.
Deletion and finalization take the same user-row lock first. No transaction or lock is
held during Firebase calls; everything mutable is revalidated under the lock.

- Concurrent claims of one number by different accounts: different user locks, so they
  race to the `UNIQUE (phone_digest)` index; exactly one commits, the others get
  `PHONE_NUMBER_ALREADY_ASSOCIATED`.
- Concurrent attempts of one account: serialized by the user lock; a new attempt supersedes
  open ones, so an older attempt can never overwrite newer intent (`ATTEMPT_STALE`). The
  `UNIQUE (open_owner_id)` constraint backs "one open attempt per account".
- Removal closes open attempts (`REMOVED`) under the same lock, so none can restore a
  removed association.
- Replay across accounts: the proof-event primary key admits one consumer.
- A rejected final transaction rolls back the association and replay event together. Telegram retains its separately committed exchange reservation.

Cleanup: start and completion delete, in bounded batches (`cleanup-batch-size`,
`FOR UPDATE SKIP LOCKED`), replay records with `retain_until <= now` and attempts with
`created_at <= now − 24 h`. No scheduled job is added; physical retention can exceed these
bounds while the feature is idle.

## 7. Abuse prevention

- App Check, primary authentication, active-account and ban enforcement apply unchanged.
- Backend per-account attempt quota: `daily-attempts` (default 10) per rolling 24 h,
  enforced in PostgreSQL across instances (`429 PHONE_VERIFICATION_RATE_LIMITED` with
  `Retry-After`).
- Request-rate bucket `phone-verification` for both POST routes: 10 tokens per 600 s per
  authenticated account per instance; the generic per-IP pre-authentication bucket also
  applies.
- Request bodies are capped (`max-body-bytes`, 8 KiB) and proof tokens (`max-proof-length`,
  4096) and JWT shape are checked before any provider call.
- There is no per-number limit: counting attempts per number across accounts would reveal
  whether someone else recently attempted a number.

**Backend limits do not limit SMS.** The Firebase client SDK calls Google directly to send
SMS; a caller can do so without ever calling Reals. SMS abuse is bounded only by
provider-side controls: Identity Toolkit `Send Verification Code per day` quota (configured
to 10), SMS region policy (Argentina only), reCAPTCHA/app verification and future App Check
enforcement for Identity Toolkit. Their effective enforcement for real SMS is **unverified**.

## 8. Rollout

### Flags and defaults

`PHONE_VERIFICATION_ENABLED=false` everywhere by default; `application-prod.yml` pins it to
`false` and startup refuses enabled verification in `prod`. Enabled verification also
requires `SHARED_CONTACTS_ENABLED=true` with `SHARED_CONTACTS_SECRET` (the master switch only
provides key material; import and disclosure remain controlled by their own flags), and
refuses `FIREBASE_AUTH_EMULATOR_HOST` outside local profiles. The Firebase verifier bean
exists only in `local-firebase`, `dev` and `prod`; elsewhere status reports
`available=false` and writes return `503 PHONE_VERIFICATION_UNAVAILABLE`.

### DEV activation (manual runbook)

The flow was activated and exercised in hosted DEV by the 2026-12-12 closure. Retain the
steps below for future environment setup; they are not a request to reconfigure DEV.
Current hosted variable values and Firebase console settings are not independently attested
by that acceptance record.

1. Firebase Console: Phone provider enabled, Argentina-only
   SMS region policy, fictional test numbers and codes configured, daily SMS quota 10.
   Never place test numbers or codes in source code, configuration files or tickets.
2. Railway DEV variables: `PHONE_VERIFICATION_ENABLED=true`, `SHARED_CONTACTS_ENABLED=true`,
   `SHARED_CONTACTS_SECRET=<protected 32+ random bytes, Base64>`; keep import/disclosure
   flags as they are. Set `PHONE_VERIFICATION_PUBLIC_BADGE_ENABLED=true` for the badge and
   `PHONE_VERIFICATION_ACTIVE_MATCH_BONUS_MAX=1` for capacity. Confirm `FIREBASE_AUTH_EMULATOR_HOST` is unset.
3. Redeploy and check the startup log has no guardrail failure; `GET /api/me/phone-verification`
   returns `available: true`.
4. Functional QA with test numbers (section 10).

Firebase test-number sign-ins produce genuinely signed ID tokens indistinguishable from
real-SMS tokens. Hosted DEV verifications therefore prove only that the flow works.

### DEV rollback after Telegram activation

V55 is additive for Firebase-only data. Before activation, a pre-Telegram binary is a rollback candidate only after confirming that both the association and attempt tables contain zero TELEGRAM rows and completing the ordinary migration compatibility checks. An attempt can exist before the first successful association.

After V56 numberless attempts exist, retain Backend and Web versions that understand the empty start body and nullable attempt digest. Drain older Telegram writers before enabling the corrected flow across DEV. V56 preserves stored digests; it does not rehash associations. After valid proof of a canonical AR mobile number, the Backend also checks whether its older spelling is reserved by a TELEGRAM association. Such an association stays reserved for its owner with its original digest. Firebase fixed-line associations remain distinct.

After activation, keep Telegram-aware Backend and Web versions throughout rollback. Older Backend versions cannot decode a TELEGRAM association in owner status, even with verification disabled, and their Firebase completion path does not check the attempt provider.

1. Disable Telegram starts and completions on every DEV Backend instance with `PHONE_VERIFICATION_TELEGRAM_ENABLED=false`. Keep the global feature, Firebase provider and existing benefit settings at their intended values. Allow requests already running on the previous configuration to finish.
2. Verify that owner status omits TELEGRAM from `availableProviders` and the compatible Web client stops offering it. Existing Telegram owners should still see their verified association. Discard pending callback state on the client and let outstanding attempts expire or be superseded normally.
3. Retain V55, provider labels, associations and attempt history. Use a compatible forward fix if more recovery is needed. Reverting to an older binary requires a separately reviewed plan covering both stored associations and attempts.

### Production activation blockers

Production also requires demonstrated N-1 compatibility across Backend and Web during mixed-version operation and rollback with Telegram associations and pending attempts present. The DEV flag procedure alone does not satisfy that release gate.

Production stays disabled until all of the following are done and reviewed:

1. Remove the startup refusal deliberately in a reviewed change.
2. Resolve or explicitly accept the shared Firebase user-directory credential-management
   risk (section 3): claims-only checks cannot recognize auxiliary or primary accounts
   whose phone credential was unlinked, and Firebase public APIs let users link, change and
   unlink credentials. Options include a dedicated Firebase project or Identity Platform
   tenant for auxiliary phone accounts, or a reviewed server-side record of auxiliary
   UIDs checked at provisioning.
3. Remove every fictional test number from the production Firebase project, revoke
   refresh tokens of auxiliary accounts created with them and purge associations created
   from test numbers (or use a project that never had them).
4. Upgrade plan / enable real SMS, validate real delivery, the region policy, the daily
   quota, reCAPTCHA/app verification and abuse alerting. The Firebase Phone provider is
   project-wide and stays usable directly against Firebase even while the backend flag is
   off; disable it in the console whenever the feature is not in use.
5. Enforce App Check on Identity Toolkit if supported for the chosen client setup.
6. Update the privacy notice and processing records (section 9) and publish them.
7. Run the real-SMS functional QA and a production-like replay/concurrency review.

## 9. Provider data processing and privacy notice

Firebase Authentication (Google) processes the phone number, SMS delivery metadata, IP
address, device/app identifiers and reCAPTCHA signals, and keeps an auxiliary Firebase user
record with the phone number until it is deleted. Reals does not delete these auxiliary
accounts automatically (they are not linked to the Reals account in the backend). Retention
of these provider records and of SMS logs follows Google's terms.

Before production activation the privacy notice must state at least: purpose (optional
phone possession verification, one number per account, future contact exclusion if
introduced), that Google/Firebase sends the SMS and processes the number, what Reals stores
(keyed digest, country, last two digits, verification time) and does not store, retention
(until removal or finalized account deletion; 30-day reservation during reversible
deletion), the recycled-number limitation, and the user's removal right. Do not publish or
change hosted legal documents from this task.

## 10. Testing and QA status

Automated (see `testing.md`): `PhoneVerificationPostgresIT` (real PostgreSQL),
`FirebasePhoneProofVerifierTest`, `FirebaseTokenFilterTest`,
`PhoneVerificationConfigurationTest`, `PhoneVerificationDisabledIntegrationTest`. Provider
calls are mocked; no SMS is sent and no Firebase connectivity is used.

Hosted DEV acceptance (developer-confirmed, 2026-12-12): verification with Firebase test
numbers and removal exercised in capacity QA (unverified limit, verified additional capacity,
restored limit after unlink); ordinary ranking preference and final phone UX accepted, including
restoration of the saved preference after reverification. This is functional evidence of the
hosted test-number flow, not independent provider inspection or real-SMS evidence. See the
[Web QA reference](../../reals-web/docs/testing.md#verified-phone-search-preference) for the
accepted Web scope and remaining device/accessibility limits.

Real SMS delivery, provider quota enforcement, individual live token-validation and secondary
Auth/App Check edge cases, visible reCAPTCHA challenge, iPhone, accessibility and the individual
adversarial replay/concurrency scenarios are not established by this acceptance. Production
activation blockers in section 8 remain unchanged.

Manual DEV QA reference (retain for targeted regression; do not repeat accepted ordinary QA
solely for documentation reconciliation):

- Verify a test number; status shows `AR` and the last two digits.
- Replace with another test number after recent sign-in; old number becomes free.
- Attempt replacement 6+ minutes after sign-in: `RECENT_AUTHENTICATION_REQUIRED`.
- Second account verifying the same number: `PHONE_NUMBER_ALREADY_ASSOCIATED`.
- Remove; request deletion and restore; finalize deletion on a disposable account and
  confirm the number is free.
- Submit the same token twice: `PHONE_PROOF_ALREADY_USED` (or `ATTEMPT_STALE` if the
  attempt was already completed).
- Confirm the primary session is unaffected and the secondary Auth state is gone after
  completion and cancellation.

## 11. Web handoff (PHONE-01-W)

Reference for the implemented Web integration and its Backend-facing requirements, not a pending
Web implementation task. Web owns its runtime/UX and detailed QA documentation; the canonical
HTTP contract remains `commons/api.md` and `commons/openapi.yaml`.

### Secondary Firebase Auth

- `initializeApp(config, "phone-verification")` with the **same** Firebase project config;
  `getAuth(secondaryApp)` with `inMemoryPersistence` (`initializeAuth(app, { persistence: inMemoryPersistence })`).
  Never use the default app for phone sign-in, never `linkWithPhoneNumber` /
  `linkWithCredential` on the primary user, never `updatePhoneNumber`.
- Use `RecaptchaVerifier` bound to the secondary Auth instance; `signInWithPhoneNumber(secondaryAuth, phoneNumber, verifier)`
  with exactly the `phoneNumber` returned by the start response.
- After `confirm(code)`, read `getIdToken()` from the **secondary** user, submit it, then
  always `signOut(secondaryAuth)` and `deleteApp(secondaryApp)` (success, failure,
  cancellation, unmount). Never store the token, the OTP or the secondary session.
- The primary session and its ID token keep authenticating every request
  (`Authorization`), together with `X-Firebase-AppCheck`.

### Flow

1. `GET /api/me/phone-verification`: render only if `available`; show `countryCode` +
   `lastDigits` when `verified`.
2. If `verified` (replacement) and the primary sign-in is older than
   `recentAuthenticationMaxAgeSeconds`, reauthenticate the primary user first
   (password prompt or Google popup), then refresh the primary ID token.
3. `POST /attempts {phoneNumber}` with international input (`+54 9 …`) **before** calling
   `signInWithPhoneNumber`. Never reuse a phone sign-in completed before the current attempt
   was created (`PHONE_PROOF_STALE`). Keep `attemptId`
   and `expiresAt`; show a countdown against `expiresAt` using `serverTime` for offset.
4. Run Firebase phone sign-in on the secondary instance.
5. `POST /attempts/{attemptId}/completion {idToken}` promptly (proof must be < 5 minutes
   old). The response is the new status.
6. Clean up the secondary instance.

### Error handling

| Code | HTTP | Web action |
| --- | --- | --- |
| `PHONE_VERIFICATION_DISABLED` | 409 | hide feature |
| `PHONE_VERIFICATION_UNAVAILABLE` | 503 | temporary; hide or retry later |
| `PHONE_VERIFICATION_PROVIDER_UNAVAILABLE` | 503 | retry completion with the same token while it is fresh, with backoff |
| `PHONE_VERIFICATION_INVALID_REQUEST` / `PHONE_VERIFICATION_BODY_TOO_LARGE` | 400 / 413 | client bug |
| `PHONE_NUMBER_INVALID` | 400 | ask for an international number |
| `PHONE_NUMBER_UNSUPPORTED_COUNTRY` | 422 | show supported countries |
| `PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED` | 403 | reauthenticate primary, retry same request (the attempt and a fresh phone token stay usable) |
| `PHONE_NUMBER_ALREADY_VERIFIED` | 409 | current number is already verified; skip SMS and keep the current association |
| `PHONE_VERIFICATION_RATE_LIMITED` | 429 | honor `Retry-After` (seconds) |
| `RATE_LIMIT_EXCEEDED` | 429 | generic bucket; honor `Retry-After` |
| `PHONE_VERIFICATION_ATTEMPT_NOT_FOUND` / `_EXPIRED` / `_STALE` | 404 / 409 / 409 | discard state, refresh status, start again |
| `PHONE_PROOF_INVALID` / `PHONE_PROOF_STALE` | 422 | restart phone sign-in for a new token (same attempt if not expired); `STALE` also covers a sign-in that predates the attempt |
| `PHONE_PROOF_IDENTITY_REJECTED` | 422 | this number cannot be verified (linked to another sign-in method); no retry |
| `PHONE_NUMBER_MISMATCH` | 422 | the code was confirmed for another number; restart |
| `PHONE_PROOF_ALREADY_USED` | 409 | refresh status (a double submit may already have succeeded); otherwise restart phone sign-in |
| `PHONE_NUMBER_ALREADY_ASSOCIATED` | 409 | "This number can't be used with this account"; never imply who owns it |
| `ACTIVE_PENALTY`, `USER_NOT_ACTIVE`, account/ban 401/403 codes | various | existing handling |
| `AUTH_METHOD_NOT_ALLOWED` | 401 | the primary Firebase account has a linked phone credential (or another disallowed method); Reals access requires unlinking it. Never link a phone to the primary user |

### Retry, cancellation and removal

- Starting again supersedes the previous attempt; there is no cancel endpoint. Abandoned
  attempts expire after `attemptTtlSeconds` and count toward the daily quota.
- Network retries of completion are safe: a repeated successful submission returns
  `ATTEMPT_STALE` or `PROOF_ALREADY_USED`; refresh status to confirm.
- `DELETE /api/me/phone-verification` removes the association (recent primary sign-in
  required when one exists) and is idempotent (`204`). It works while the feature is
  disabled.

### Test configuration

Hosted DEV uses Firebase test numbers configured in the console (no SMS). The Web DEV
build must use the same Firebase project and App Check configuration as the primary app.
Do not commit test numbers or codes. The local Auth emulator is not accepted by hosted
backends.

### Known limitations

No cryptographic binding of the phone token to the attempt (only replay and attempt-relative
time checks); recycled numbers; claims-only detection of phone-linked identities; shared
Firebase project (section 3); SMS abuse bounded only by provider controls; Firebase
auxiliary accounts are not cleaned up.
