# API

This file summarizes the current controller surface for human readers.
The formal OpenAPI contract lives in `openapi.yaml`.

## Security Headers

Most Android-facing `/api/**` calls use two independent security headers:

```http
X-Firebase-AppCheck: <token>
Authorization: Bearer <Firebase ID token>
```

Firebase App Check attests the calling app and Firebase Authentication
identifies the user. App Check does not replace user authentication,
authorization, rate limiting, legal gates, TLS or domain validation. Stable App
Check failures are `401 MISSING_APP_CHECK_TOKEN`, `401 INVALID_APP_CHECK_TOKEN`
and `503 APP_CHECK_VERIFICATION_UNAVAILABLE`, using the normal JSON error
shape.

The App Check token must not be sent through query parameters, URLs, cookies or
request bodies. The header may also be present on `/api/ping`; the backend may
ignore it there. `APP_CHECK_VERIFICATION_UNAVAILABLE` is recoverable and clients
should not retry it in a tight loop. Replay protection and limited-use tokens
are intentionally deferred.

## Health

- `GET /api/ping`: returns `{ "status": "ok" }`.

## Users


- `POST /api/me/provision`: create or link the authenticated Firebase identity to a local backend user. This is the only Firebase flow endpoint that provisions a missing local user. The first successful Reals provisioning flow sets the immutable backend-owned `authOrigin`; later Firebase provider metadata or provider ordering does not rewrite it.
- `POST /api/auth/password-reset`: public Firebase-bearer-optional password reset request. Body: `{ "email": "user@example.com" }`. Syntactically valid requests return `202 Accepted` with no account-existence, auth-origin, deletion-state or Firebase-delivery disclosure. App Check still applies when enforced.
  Eligible delivery is asynchronous through a bounded in-memory executor; `202` does not guarantee email delivery. Saturation, failure or shutdown can lose requests without changing the response. See `docs/security-mvp.md` for limits and shutdown semantics.
- `GET /api/me`: fetch the authenticated user.
- `GET /api/me/bootstrap` returns `account` as in `GET /api/me`, nullable `profile` (id, userId, status, countryCode, phoneVerified), `legalStatus` and `currentDocuments` (the existing legal response objects). Status and definitions use the same configured document versions. An unprovisioned Firebase identity receives the existing 403 ACCESS_DENIED. Web must use the explicit provisioning flow. A pending-deletion account receives its recovery timestamps and null for all three other fields.
- `GET /api/me/home/snapshot` returns the full `home`, nullable owner `profile` (id, userId, status, displayName), `statusBefore` (the Home status response sampled before projection), nullable projected `nextRefreshAt` and Boolean `reconciled`. A matching baseline version allows the database update to clear dirty and replace the refresh boundary. On a version mismatch the update preserves the newer row. The returned status always describes the baseline, including its original deadline.
- Web startup should fetch bootstrap, handle recovery, provisioning and required legal actions, then fetch the snapshot when eligible for Home. Use both refresh boundaries and the baseline server time in the existing deadline handling. On failed reconciliation recheck status before treating Home as current. Ordinary startup falls from seven GETs across five stages to two GETs across two stages. This removes repeated authenticated request checks, a separate status lookup, the extra owner profile fetch and editor photo lookups. Verify statement counts and cold/warm startup timing in DEV after Web integration, including time before the first request.
- `GET /api/me/home`: fetch the authenticated user's current app state for home/navigation. Includes profile status, matchmaking availability, active interaction counts, pending actions, next steps and passive notices. Home is an explicit navigation contract; clients should not infer actions from raw match or connection states.
- `GET /api/me/home/status`: fetch the authenticated user's persisted Home `version`, `dirty` flag, nullable `nextRefreshAt` wake-up marker and `serverTime`. This is cheap and does not aggregate full Home state.
- `GET /api/me/home/pending`: fetch lightweight pending/actionable Home navigation state with the current Home `version`. It returns pending actions, next steps and passive notices without partner summaries, matchmaking availability or active interaction counts.
- `PUT /api/me/push-tokens`: register or refresh the authenticated user's Android FCM device token. Body: `{ "token": "...", "platform": "ANDROID" }`. Returns `{ "registered": true }`.
- `DELETE /api/me`: schedule soft deletion for the authenticated user account. The account remains recoverable during `account.deletion.recovery-window-days`.
- `POST /api/me/reactivation`: reactivate an account that is still inside the deletion recovery window.
- `POST /api/me/deletion/finalization`: for an already deleted account, irreversibly abandon recovery immediately by using the same permanent-finalization behavior as the scheduled finalizer.
- `POST /api/me/local-dev/email-verification`: local-only `local-firebase` helper gated by `local-dev.firebase.email-auto-verification-enabled=true`. Requires an authenticated provisioned Firebase-backed `ROLE_USER`, marks only the caller's Firebase Auth account `emailVerified=true` through Firebase Admin, returns `204`, and does not mutate PostgreSQL or profile state. The client must reload Firebase user state and force-refresh the ID token before using normal photo upload/replacement and profile activation.
- `GET /api/legal/documents/current`: unauthenticated endpoint that returns the current configured legal document catalog. When App Check is enabled, it still requires `X-Firebase-AppCheck`. It may return an empty `documents` array.
- `GET /api/me/legal-status`: authenticated authoritative status for current configured legal document versions only.
- `POST /api/me/legal-document-actions`: authenticated factual record that the current user performed `ACCEPTED` or `ACKNOWLEDGED` for a configured legal document type/version. Returns `201 Created` for a new row and `200 OK` for an identical replay.

Administrative penalties are account bans; a confirmed safety report that applies a temporary ban also records an internal negative reliability event against the reported user. After a valid Firebase token resolves to an `ACTIVE` backend user, the backend rejects an effective temporary ban with `403 ACCOUNT_TEMPORARILY_BANNED` and top-level `expiresAt`, or an effective permanent ban with `403 ACCOUNT_PERMANENTLY_BANNED` and no expiry. Temporary bans are effective only while `active=true` and `now < expiresAt`; at exact `now >= expiresAt`, access is allowed even if the cleanup job has not yet marked the row inactive. A permanent ban is effective while `active=true` and `expiresAt=null`. Permanent-ban creation fully contains active engagements. Temporary-ban creation always removes the user from matchmaking and selectively contains only engagements whose actionable window is not viable after the effective expiry plus the configured resume margin.

Legal document support records factual user actions:
`User X performed action Y for legal document type Z, version V, content
SHA-256 H, at time T`.
The source of truth is `user_legal_document_actions`. `AuditEvent` is secondary
operational evidence and stores only document type, version, content SHA-256 and
action metadata.
The compliance source of truth is the current `legal.documents` catalog plus
`user_legal_document_actions`.

Clients do not submit or choose legal content hashes. `POST
/api/me/legal-document-actions` keeps the request body as document type,
document version and action only. When recording a new action, the backend
resolves the current configured legal document and copies its canonical
`content-sha256` server-side. Current user-facing legal responses do not expose
the persisted content hash.

Protected participation/content writes are backend-gated by current legal
status and may return `409 LEGAL_ACTION_REQUIRED`. The generic error does not
list missing documents; clients should call `GET /api/me/legal-status` for the
authoritative detailed status and `GET /api/legal/documents/current` for URL
metadata. An empty legal catalog means requirements are satisfied. Historical
actions stay persisted but do not satisfy a newer configured version. Legacy
actions without a stored content SHA-256 and historical actions with a different
content SHA-256 also do not satisfy the current configured document.

The gate applies to profile creation/editing/activation/match filters/profile
authenticity verification/private affinity-answer writes/photo upload/photo
reorder/photo replacement, entering matchmaking, sending chat messages,
first-chat guidance next requests, visual personal-message writes, positive
first-chat and visual decisions, and scheduling proposal
submission/acceptance/partner proposal rejection.

Reads remain available. Account deletion/reactivation, legal endpoints, chat
exit/cancellation/safety operations, safety reports, queue inspection/leaving,
push-token registration, admin endpoints, actuator endpoints and local-dev
tooling are not gated. `REJECTED` first-chat and visual decisions remain
available; only `APPROVED` requires current legal compliance.

Reference-data reads such as `GET /api/reference/countries`, `GET
/api/reference/affinity-questions` and `GET /api/reference/profile-questions`
are authenticated under the normal `/api/**` -> `ROLE_USER` rule, but are not
legal-compliance gated and do not require an existing profile.


## Public Profile Questions

Public profile questions are separate from private affinity questions. Profile
questions are free-text, single-line, optional profile-owned answers. Users may
save answers for any active catalog question, edit them, delete them and replace
the ordered public selection without deleting other saved answers. At most three
answered current questions may be selected for public display; zero selections is
valid.

- `GET /api/reference/profile-questions`: authenticated reference catalog read.
  Returns active questions only, in catalog order, without the internal `active`
  flag.
- `GET /api/me/profile/question-answers`: authenticated private read for the
  current user. Returns every saved answer, including unselected and stale
  semantic-version answers, with `current`, semantic version and timestamps.
- `PUT /api/me/profile/question-answers/{questionId}`: legal-gated create or
  update. The answer is trimmed, must be nonblank single-line plain text and may
  contain at most 160 characters after normalization. The current question
  semantic version is stored. Existing selection position is preserved.
- `DELETE /api/me/profile/question-answers/{questionId}`: legal-gated idempotent
  delete. Deleting a selected answer compacts remaining selected positions.
- `PUT /api/me/profile/question-selections`: legal-gated full replacement. The
  request order defines contiguous public positions 1..3. Every selected id must
  have a saved current answer for an active catalog question. Failed validation
  leaves previous positions unchanged.

Profile-question mutations do not activate a draft profile and do not move an
active profile back to draft. Selected current answers are exposed only through
`GET /api/matches/{matchId}/visual-profile` after the normal visual-content
access guard succeeds. Unselected answers, stale semantic answers, timestamps
and semantic/content versions are never returned to counterparts.


For first-chat navigation, `GET /api/me/home` exposes a
`pendingActions[]` item with `type = FIRST_CHAT` only while the match remains in
`CHAT_ACTIVE`, the first chat exists, the chat is active, the chat has not
expired and the current user has not decided. Once the current user decides, the
action disappears from Home.

First-chat countdowns in the client are advisory UX. The backend remains the
source of truth: absolute timeout uses `expiresAt`/`timeoutAt`, and inactivity
timeout uses `inactivityExpiresAt`. In first-chat decision-only state,
`inactivityExpiresAt = null` and inactivity timeout is disabled; the original
absolute timeout still applies. Mutating endpoints reject stale first-chat
actions with `CHAT_EXPIRED` for absolute timeout or `CHAT_ABANDONED` for
inactivity timeout.

For visual review navigation, Home exposes a `pendingActions[]` item with
`type = VISUAL_REVIEW` only while the match remains in `VISUAL_PHASE`, the
visual review exists, server time is greater than or equal to the review
availability timestamp, the visual phase has not expired and the current user
has not decided. Expired, hidden-not-yet-available or already-decided visual
reviews are not returned as actions. For a currently actionable visual review,
both `GET /api/me/home` and `GET /api/me/home/pending` include
`visualStartedAt`, the authoritative availability/start of the usable
visual-review window, and `visualExpiresAt`, the authoritative expiration of
that window, on the pending action. Both fields are `null` for pending actions
that are not `VISUAL_REVIEW`.

When a delayed visual review is hidden, `/api/me/home/status` may expose
`nextRefreshAt`, the earliest unconsumed server-side Home wake-up marker for the
user. Clients should compare it to the response `serverTime`; when
`serverTime >= nextRefreshAt`, a full `GET /api/me/home` refresh reconciles the
marker. The marker may remain in the past until that full Home refresh succeeds.

For scheduling navigation, Home exposes a `nextSteps[]` item with
`type = SCHEDULING` only while the connection is in `SCHEDULING_PHASE`. Both
`GET /api/me/home` and `GET /api/me/home/pending` include `createdAt`, the
current `ScheduleNegotiation.createdAt` and progress start, and
`schedulingExpiresAt`, the parent `Connection.schedulingExpiresAt` and progress
end, on that next step. Both fields are `null` for next steps that are not
`SCHEDULING`.

When a visual review first becomes available, the backend no longer sends an
immediate availability push. At `VisualReview` creation time it persists
`reminderEligibleAt`, calculated from the configured visual-review duration so
that the reminder becomes eligible when 40% of the phase remains. The
`VisualReviewReminderNotificationJob` runs approximately every 30 minutes and
attempts a privacy-safe external push with type `VISUAL_REVIEW_REMINDER` only
for each participant whose own visual decision is still pending. The provider
payload includes a display title/body plus data fields; the data contract
contains only `type` and `matchId`. Tap behavior remains a client concern and
Home remains the source of actionable state. Delivery is
deduplicated per user, notification type and match id. Legacy visual reviews
whose `reminderEligibleAt` is `null` are ignored unless manually backfilled
outside Flyway. There is no internal notification inbox, notification bell or
unread count.

Notification preferences are authenticated account settings under
`/api/me/notification-preferences`, not Profile data. `GET` returns
`activityEnabled`, `remindersEnabled` and `availabilityEnabled`; `PUT` replaces
that complete configurable state and returns the authoritative result. The PUT
payload must include all three non-null booleans; incomplete or null fields are
rejected as malformed requests. Missing preference rows default to enabled, so
existing users preserve current push behavior without backfill. Current group
mapping is:

- `ACTIVITY`: `MATCH_FOUND`, `VISUAL_REVIEW_AVAILABLE`,
  `SCHEDULING_AVAILABLE`, `SCHEDULING_PROPOSALS_RECEIVED`,
  `SCHEDULING_CONFIRMED`, `SECOND_CHAT_STARTED`.
- `REMINDERS`: `VISUAL_REVIEW_REMINDER`, `SECOND_CHAT_REMINDER`.
- `AVAILABILITY`: `MATCHMAKING_AVAILABLE`.
- `SYSTEM`: internal and always allowed. `MATCH_FOUND_INVALIDATED` is SYSTEM
  and is not exposed as a public toggle.

These backend groups are independent from Android notification channels.
Suppressed configurable notifications persist a delivery row with
`SKIPPED_USER_PREFERENCE` before token lookup and remain deduplicated by
`(userId, notificationType, aggregateId)`, so re-enabling a group does not send
an already-handled aggregate retroactively.


`MATCHMAKING_AVAILABLE` is currently triggered only by recovery from the rolling
Visual Advancement Cap. When a newly created `VisualReview` makes a participant
cap-blocked, backend reconciliation persists at most one pending durable
availability-notification episode per user and stores the cap service's current
`nextAvailableAt` as a wake-up hint. Because the cap window is rolling and
already-admitted first chats may still advance to Visual Review, valid overshoot
can move that pending episode's `nextCheckAt` later; the backend reuses
`VisualAdvancementCapService.statusFor(...)` instead of duplicating threshold
math. A scheduled self-healing pass also discovers users currently at or over
the configured cap from `visual_reviews` plus both `matches.user_a_id` and
`matches.user_b_id`, without mutating Home read endpoints or hardcoding runtime
cap configuration.

When a pending episode is due, the backend first revalidates the current Visual
Advancement Cap with the authoritative backend clock. If still blocked, the
pending episode remains pending and its `nextCheckAt` is updated to the current
cap threshold. If the visual cap has cleared, the backend then checks current
queue state and `MatchmakingAvailabilityService`. The push is sent only when the
user is not already queued and can actually search. If another blocker remains
(for example profile, penalty, active MATCH/CONNECTION capacity, deletion or
queue state), the visual-cap episode is terminally cancelled without sending and
is not kept around waiting for unrelated blockers. The provider payload is
privacy-safe: title `Ya podés buscar de nuevo`, body `Cuando quieras, podés
volver a buscar a alguien nuevo.`, data `{ "type": "MATCHMAKING_AVAILABLE" }`,
normal Android priority, one-hour TTL and tag `matchmaking-availability`. Backend
delivery deduplication uses the episode UUID as `aggregateId`, so future
independent cap episodes can notify independently.

When a second chat has a confirmed scheduled time and the connection is still
`SECOND_CHAT_SCHEDULED`, `SecondChatReminderNotificationJob`
attempts privacy-safe external push reminders per participant before
`confirmedDateTime` using the list `notifications.second-chat-reminder.minutes-before`
(default `[10]`). Overdue reminder targets may be recovered while still useful:
an older, larger lead time stops being eligible once the next closer configured
reminder range applies, and no reminder is sent after the confirmed start time.
The notification type is `SECOND_CHAT_REMINDER`; the provider payload includes
a display title/body plus data fields. The data contract contains only `type`,
`connectionId` and `availableAt`. Delivery is deduplicated per user,
notification type, connection id and lead time. Android FCM uses
`second-chat-<connectionId>` as the notification tag and caps transport TTL at
the confirmed start time.

After a confirmed second-chat start, `SecondChatStartNotificationJob` attempts
a privacy-safe external push with type `SECOND_CHAT_STARTED` only for
participants who have not joined. The default window is
`confirmedDateTime <= now <= confirmedDateTime + 5 minutes`; later scheduler
runs skip stale starts. The job runs every 4 minutes by default so normal
fixed-delay execution has slack inside the five-minute window. The provider
payload includes `type`, `connectionId`, `matchId` and `availableAt`. The
backend title is `Tu segunda charla ya empez?` and the body is `Entr? ahora a
Reals para sumarte.` Android FCM uses `second-chat-<connectionId>` as the same
replacement tag as the second-chat reminder, and transport TTL is capped at the
configured second-chat on-time cutoff. Delivery is deduplicated per user,
notification type and `secondChatStartedAggregateId(connectionId)`.

Home returns `matchmaking` for search UX:

- `inQueue`: current user is already in matchmaking queue.
- `canSearch`: current user may attempt to enter matchmaking now. This is
  informative for UX; `POST /api/matchmaking/queue` remains the transactional
  authority.
- `blockedReason`: stable code/message when search is blocked by profile,
  penalty, active engagement limits or the rolling Visual Review advancement
  cap. `blockedReason.nextAvailableAt` is populated for
  `VISUAL_ADVANCEMENT_LIMIT_REACHED` with the absolute backend timestamp when
  the oldest counted advancement leaves the rolling window.

Home also returns `activeInteractionsSummary`:

- `activeInitialCount`: visible pending initial-stage actions for the current
  user. It does not count an interaction while the current user is only waiting
  for the other person's hidden decision.
- `activeConnectionCount`: visible active connection next steps. Read-only and expired cards are excluded.
- `hasPendingSchedulingConnection`: boolean that indicates at least one
  non-dismissed, non-blocked connection is internally waiting for scheduling
  preparation. It intentionally avoids exposing an exact internal count.
- `actionableConnectionCount`: visible connection next steps requiring action.

The lightweight pending endpoint intentionally omits partner summaries. Clients
that need full profile/matchmaking context should call `GET /api/me/home`,
which remains the source of truth for the complete Home contract. Future clients
can poll `GET /api/me/home/status` and call the full Home endpoint only when the
persisted version changes.

Bruno debug requests for this `local-firebase` flow live under
`bruno/reals-backend-happy-path/11 - Home Polling Debug`; they use Firebase
`Authorization: Bearer ...` tokens, not `X-Dev-User-Id`.

`nextSteps[]` includes `SCHEDULING`, `SECOND_CHAT_SCHEDULED`,
`SECOND_CHAT_AVAILABLE`, `SECOND_CHAT_EXPIRED` and
`SECOND_CHAT_READ_ONLY` items. `SCHEDULING_PENDING`
is not actionable and is surfaced through
`activeInteractionsSummary.hasPendingSchedulingConnection` plus one generic
`passiveNotices[]` item with `type = SCHEDULING_PREPARING` until the activation
job moves the connection to `SCHEDULING_PHASE`. The passive notice has no
`count` field and does not reveal whether one or multiple connections are being
prepared. Pending scheduling still occupies internal capacity through
connection locks, but Home surfaces only this generic preparation state until
scheduling is activated.

`SCHEDULING_PENDING` is advanced by `SchedulingActivationJob`, not by user
actions and not by `SchedulingNegotiationTimeoutJob`. The scheduling timeout is
actionable only after the connection reaches `SCHEDULING_PHASE`; activation
recalculates `schedulingExpiresAt` from that moment.

Second-chat next steps include `secondChat.availableAt` when a confirmed
negotiation exists. This value is the agreed second-chat start time in ISO-8601
format with offset, for example `2026-06-19T21:00:00Z`. Clients may enable
entry at `availableAt`; before that time, render the agreed time.
`secondChat.entryClosesAt` is the backend-calculated entry cutoff for the
current user, derived from the configured
`chat.second-chat.entry-window-minutes`, and participants who have not joined
may enter only while `serverTime < entryClosesAt`. `secondChat.myAttendanceStatus`
is the current user's attendance status. `secondChat.expiresAt` is the end of
the absolute writable second-chat window, and `secondChat.durationMinutes`
exposes the configured maximum writable duration so clients do not hardcode it.
In `SECOND_CHAT_SCHEDULED`, `secondChat.chatId` is absent until
`POST /api/connections/{connectionId}/second-chat/join` materializes the second
chat row. If join is called before `availableAt`, it returns conflict with
`SECOND_CHAT_NOT_AVAILABLE_YET`. If it is called at or after `entryClosesAt`
for a user who has not joined, it returns conflict with
`SECOND_CHAT_ENTRY_CLOSED` and does not create a chat for that user.
When the current user has not joined and `serverTime >= entryClosesAt`, Home
returns `SECOND_CHAT_EXPIRED` as a recent, dismissible interaction rather than
an active/actionable second chat. This effective read-side state is derived
without mutating the connection and does not require `SecondChatLifecycleJob` to
have run. If the lifecycle job later closes a zero-attendance connection without
materializing a second-chat row, Home continues to return
`SECOND_CHAT_EXPIRED` until the user dismisses it or until
`entryClosesAt + chat.second-chat.read-only-retention-minutes`; historical
expired items do not increment active/actionable connection counts. A user who
already joined with `ON_TIME` or `LATE` is not converted to
`SECOND_CHAT_EXPIRED` at the entry cutoff. After terminal chat expiration, Home
may return `SECOND_CHAT_READ_ONLY` with `secondChat.chatStatus = EXPIRED` and
`secondChat.readOnlyUntil`; clients can show prior messages but must not allow
sending new messages. Once
`SecondChatLifecycleJob` closes the read-only chat, it disappears from Home.
Users may also hide a finished or otherwise non-actionable second chat from
their own Home with
`POST /api/connections/{connectionId}/second-chat-dismissal`. This dismissal is
persisted per authenticated user and connection. It does not delete messages,
close the chat globally or affect the other participant's Home.

Most current-user flows should prefer `@CurrentUserId` instead of accepting arbitrary user ids.

User-generated text fields are plain text. The backend rejects control
characters and markup delimiters `<` / `>` in profile text,
visual personal messages and cancellation/report details. First and Second Chat messages
accept literal angle brackets and line breaks. Frontends must render
these values as text, not HTML.

## Profiles

- `POST /api/me/profile`: create the authenticated user's profile.
- `GET /api/me/profile`: get authenticated user's profile.
- `PATCH /api/me/profile`: update authenticated user's editable profile fields.
- `POST /api/me/profile/activation`: activate authenticated user's profile. Requires the current Firebase ID token to have `emailVerified=true`; otherwise returns `409 EMAIL_NOT_VERIFIED` with message `Verificá tu email antes de activar el perfil.` Email verification is not required for profile creation, editing, photo deletion, photo reorder or match-filter configuration.
- `PUT /api/me/profile/match-filters`: replace matchmaking preferences. Body: `intention`, `lookingForGenders`, `preferredMinAge`, `preferredMaxAge`, `maxDistanceKm`.
- `POST /api/me/profile/authenticity-verification`: optionally run profile authenticity verification for the authenticated user's profile. Profile Authenticity Verification is not legal identity verification. With provider `none` outside `prod`, the MVP compatibility path may mark the profile `VERIFIED`; this does not represent liveness, face comparison, legal identity, document verification or age assurance. With provider `none` in `prod`, verification is unavailable and returns `409 AUTHENTICITY_VERIFICATION_NOT_CONFIGURED`; no `VERIFIED` state is persisted.
- `GET /api/reference/affinity-questions`: list the server-authoritative Spanish affinity-question catalog, including catalog version, visible categories, active questions, prompt text, answer type and ordered answer options. The response intentionally omits ranking policies, conversation policies, matrices, weights and hidden scoring configuration.
- `GET /api/me/profile/affinity-answers`: list only the authenticated user's private affinity answers.
- `PATCH /api/me/profile/affinity-answers`: partial idempotent upsert for private affinity answers. Only included question ids are modified; omitted answers remain unchanged. Duplicate question ids return `400 DUPLICATE_AFFINITY_QUESTION`; missing, inactive, deprecated or unsupported questions return `400 INVALID_AFFINITY_QUESTION`; invalid options return `400 INVALID_AFFINITY_ANSWER`. The current catalog semantic version is stored with each answer. Requires current legal requirements and an existing `DRAFT` or `ACTIVE` profile; verified email is not required.
- `DELETE /api/me/profile/affinity-answers/{questionId}`: delete only the authenticated profile's answer for one normalized question id. Unlike `PATCH`, deletion does not require the question to be active or present in the current catalog, so stale, deprecated or removed private answers can be cleared. Deleting a nonexistent owned answer is an idempotent no-op. Requires current legal requirements and returns the complete remaining answer list.
- `POST /api/me/profile/photos`: add a profile photo using multipart file upload with `file` and `position`.
- `GET /api/me/profile/photos`: list profile photos.
- `PUT /api/me/profile/photos/reorder`: reorder authenticated user's existing profile photos. The JSON body must include every current photo exactly once with final positions from 1 to 9; holes are allowed. This only changes `position`, does not reupload files, does not re-run validation or moderation, and does not move an active profile back to draft.
- `DELETE /api/me/profile/photos/{photoId}`: delete photo by id.
- `PUT /api/me/profile/photos/{photoId}/file`: replace an existing photo file by id.

Profile location fields are:

- `city`: free text.
- `countryCode`: canonical uppercase ISO 3166-1 alpha-2 country code, for example `AR`, `UY`, `BR`, `CL`, `ES` or `US`.

Profile create/update requests accept alpha-2 country codes case-insensitively
and trim surrounding whitespace before persistence. Display names such as
`Argentina`, alpha-3 codes such as `ARG`, unknown codes such as `ZZ`, malformed
codes and blank values are rejected. Invalid profile country values return
`400 INVALID_PROFILE_COUNTRY`.

Clients should fetch allowed country values from:

- `GET /api/reference/countries`

The response is a complete authenticated reference list:

```json
[
  {
    "code": "AR",
    "displayName": "Argentina"
  }
]
```

`code` is the value to submit as `countryCode`; `displayName` is Spanish UI
text. The backend builds this country catalog once from the Java runtime ISO
country list, uses `Locale.forLanguageTag("es")` for display names, sorts by
Spanish display name with country code as tie-breaker, and keeps immutable
in-memory list/set state. It does not call an external country API, GeoNames,
Redis or Caffeine for this data.

Affinity answers are always private. They are returned only through the
authenticated current-profile endpoints and are not exposed through another
user's profile, match responses, visual review, first-chat responses, Home,
partner summaries or counterpart-facing endpoints. New first chats may derive
immutable prompt-text snapshots, and visual review may expose positive shared
category indicators. Neither output includes answer codes, answer labels,
question ids in visual review, semantic versions, conversation kinds,
conversation potential, scores, percentages, shared-question counts, confidence
or affinity factors. Matchmaking ranking and eligibility behavior are unchanged.

Private affinity write operations serialize on the authenticated user's profile
row. `PATCH` and `DELETE` use the same lock order: resolve current profile,
acquire a pessimistic write lock on that profile, then read and mutate
`affinity_question_answers`. Reads do not acquire this lock.

Affinity question `semanticVersion` changes represent answer meaning or
comparison-semantics changes. A stored answer whose semantic version no longer
matches the current catalog is excluded from pairwise affinity evaluation until
the user answers the current semantic version. `contentVersion` changes are
wording-only and do not invalidate stored answers. Missing answers are neutral
and never count as incompatibility.

Photo response `url` values are renderable read URLs generated by the backend
from each photo's stored object key. Storage keys and bucket names are never
returned to clients. For private S3/R2/MinIO storage these URLs may be presigned
and time-limited, so clients should use them for display and refetch photo
responses when needed instead of persisting URLs permanently.

Adding a profile photo and replacing an existing photo file require the current
Firebase email to be verified. List, read, delete, reorder and non-photo profile
edits do not gain this verified-email gate from photo upload hardening.

Photo upload validation has two separate fields. `validationStatus` is the
blocking technical upload result for file type, size, decoding and dimensions.
The server accepts only actual JPEG and PNG content whose declared multipart
content type matches the detected format. WebP and other formats are rejected.
Accepted images are normalized server-side to metadata-stripped `image/jpeg`;
EXIF orientation is applied, transparent PNG pixels use a fixed neutral
background, and neither object storage nor moderation receives original source
bytes when normalization changes them. Defaults are 5 MiB compressed size, 6000
input width, 6000 input height, 20,000,000 input pixels, 2048 maximum output
dimension and JPEG quality `0.88`.
Successful technical image validation is not semantic person/full-body
validation. Outside `prod`, the temporary MVP shortcut still returns
`isPersonPhoto=true`, `isFullBody=true` and `validationStatus=VALIDATED`. In
`prod`, startup guardrails reject provider `none`; if those guardrails are
bypassed, the defensive no-provider path leaves technically valid photos as
`isPersonPhoto=false`, `isFullBody=false` and `validationStatus=PENDING`.
With `PROFILE_PHOTO_MODERATION_PROVIDER=sightengine` in `prod`, the backend
makes one Sightengine multipart request after technical validation and uses real
face presence only as an MVP person-photo signal. DEV rejects `sightengine` and
uses the provider `none` compatibility path, so it makes no Sightengine calls.
At least one `faces` entry sets
`isPersonPhoto=true`; zero real faces sets `isPersonPhoto=false`.
`artificial_faces` do not count. Successful Sightengine analysis always persists
`validationStatus=VALIDATED` and `isFullBody=false`. This is not facial
recognition, profile authenticity verification, legal identity verification,
face matching, liveness, age estimation, minor detection or full-body detection.

Profile authenticity verification is a separate profile trust state. The future
target is a liveness-derived live reference plus provider-neutral facial
comparison signals for current candidate person photos
(`validationStatus=VALIDATED && isPersonPhoto=true`). `isPersonPhoto` selects
comparison candidates; it does not prove that the detected person is the
verified user. Reals policy uses configurable thresholds: by default, an
accepted live reference, at least 3 `MATCHED` candidate person photos and at
most 0 `CONTRADICTORY` candidate person photos are required for automatic
`VERIFIED`. `MATCHED` is positive evidence, `UNRESOLVED` is neutral and
`CONTRADICTORY` is comparable facial evidence inconsistent with the accepted
live reference. Group photos can be `MATCHED` when at least one comparable face
matches the live reference, and non-person photos are excluded from face
comparison. Old, distant, side-profile, obscured or otherwise poor comparisons
may be `UNRESOLVED` and do not automatically invalidate the profile. Strong
contradictory evidence prevents automatic verification under the default
zero-contradiction policy, but it does not prove fraud and currently produces
`NEEDS_REVIEW`, not automatic `REJECTED`. Uploading, replacing or deleting a
profile photo invalidates a previous authenticity result to `STALE` and sets
`authenticityVerified=false`; reordering photos does not. The Sightengine path
currently sets `isPersonPhoto` from detected real-face presence only, so this
skeleton does not solve body-only person consistency without a comparable
visible face.

`moderationStatus` is the content-moderation result. With provider `none`
outside `prod`, the MVP compatibility path returns `APPROVED` without external
review. With provider `none` in `prod`, uploads may proceed but persist
`NEEDS_REVIEW`. With provider `sightengine` in `prod`, the same single provider
response also feeds Reals moderation policy for sexual explicit, sexual
suggestive, violence/threat, gore and hate/extremism signals. Sexual suggestive
uses Sightengine `very_suggestive`, `suggestive` and concerning
`suggestive_classes` scores such as `visibly_undressed`, `lingerie`,
`suggestive_pose`, `suggestive_focus`, `sextoy` and `nudity_art`; it ignores
`mildly_suggestive` and ordinary swimwear-like classes such as `bikini`.
Reject thresholds produce `REJECTED`, review thresholds produce `NEEDS_REVIEW`,
and otherwise moderation is `APPROVED`. The default sexual-suggestive review
threshold is `0.50` and has no automatic reject threshold. `NEEDS_REVIEW`
enters the existing admin review queue. Automatic provider moderation does not
create safety reports, child-safety
reports, blocks, penalties, bans or account deletions. Production defaults to requiring
`moderationStatus=APPROVED` for activation through
`PROFILE_PHOTO_REQUIRE_MODERATION_APPROVAL_FOR_ACTIVATION=true`.

Upload and replacement share a single-instance global concurrency guard. With
the default limit of two pipelines, an additional concurrent request fails
immediately with `503 PROFILE_PHOTO_UPLOAD_BUSY` and `Retry-After: 1`. Upload
and replacement also share the authenticated post-auth rate-limit group
`profile-photo-uploads`, keyed by backend user id, defaulting to 12 requests per
60 seconds. Delete and reorder do not consume that bucket. The concurrency guard
and rate-limit buckets are single-instance/in-memory controls. Servlet
multipart parsing happens before the controller acquires the semaphore, so
deployment gateways should enforce an equivalent request-body limit before the
request reaches the application.

`PhotoValidationStatus.PENDING` and `PhotoModerationStatus.NEEDS_REVIEW` are
separate states. Validation `PENDING` means semantic person/full-body analysis
has not produced a result. Moderation `NEEDS_REVIEW` means content moderation
requires a human admin decision.

## Matchmaking

- `POST /api/matchmaking/queue`: enqueue authenticated user. Body requires current search location: `latitude`, `longitude`, optional `accuracyMeters`. This operation is idempotent: if the user is already queued, it keeps a single queue entry and refreshes `latitude`, `longitude` and `accuracyMeters`. It rejects new search with `VISUAL_ADVANCEMENT_LIMIT_REACHED` when the user has reached the rolling Visual Review advancement cap; clients can refresh Home for the authoritative `nextAvailableAt`.
- `DELETE /api/matchmaking/queue`: remove authenticated user from queue.
- `GET /api/matchmaking/queue`: check queue status for authenticated user.

After enqueueing, clients should poll `GET /api/me/home` to discover whether the
queue entry has become an active match. Do not infer match/chat ids locally.

## Matches

- `GET /api/matches/{matchId}`: fetch match details and linked connection id if present. Includes `visualExpiresAt` when a visual review deadline exists for the match.
- `GET /api/matches/{matchId}/chat`: fetch active first chat for match. Includes `partner`, `myDecision`, `partnerDecision`, `expiresAt`, `inactivityExpiresAt`, `serverTime` and nullable `guidance` metadata. New first chats initialize guidance; legacy rows may return `guidance = null`. `inactivityExpiresAt = null` while exactly one participant has approved and the other remains pending. Clients may use `serverTime` as an advisory backend clock snapshot for first-chat countdown and suggestion UX; the backend remains authoritative for mutations and expiration decisions, and does not own suggestion visibility or local dismissal. Optional `favoriteSong` (Song shape) is the partner's favorite song disclosed to the requesting participant only; it is omitted when not disclosed, and clients treat absent and `null` alike. Both participants become eligible together at the shared guidance transition, derived from current guidance: `questionOrdinal > 1` or `completed = true` (each requires both participants' next requests; in a single-question configuration shared completion is the equivalent). One participant's pending request on the first question (`myNextRequested = true`) authorizes neither side. Failed or repeated next requests change nothing; `guidance = null` never discloses. It is also withheld unless, at `serverTime`, the chat is an `ACTIVE` first chat with no due absolute-timeout or inactivity outcome (`serverTime >= deadline` is due), the match is `CHAT_ACTIVE`, both participants have an `ACTIVE` account without an effective ban (profile activation status is not a condition: a profile moved back to `DRAFT`, for example by a photo mutation, keeps disclosure in the open chat), the pair is not blocked, the chat is not decision-only and no `MUTUAL_CANCEL` request is `PENDING`; these conditions are re-read after the song lookup, so a transition committed before it withholds the song; a chat that is terminal, already due or not the requester's returns the existing error instead. The song comes only from fresh stored metadata (as on the visual profile): a removed selection, one validated 30 days or more ago, or music being disabled yields no `favoriteSong`, and the read makes no music-provider request. The read stays side-effect free with `Cache-Control: private, no-store`.
- `GET /api/matches/{matchId}/visual-profile`: fetch partner profile only while visual content is available. During `VISUAL_PHASE`, the visual review must exist, server time must be greater than or equal to its availability timestamp, and its `visualExpiresAt` deadline must still be in the future by server time. After `VISUAL_APPROVED`, a non-closed connection for the same match must exist and include the requester. Blocked pairs, unrelated users, `CHAT_ACTIVE`, `CHAT_REJECTED`, `VISUAL_REJECTED` and `EXPIRED` matches are denied. The response includes only partner photos whose `moderationStatus=APPROVED`, with freshly generated read URLs only for those included photos. `NEEDS_REVIEW` and `REJECTED` profile photos remain visible to owner/admin paths but are not externally visible here. The response also includes `visualExpiresAt`, `myPersonalMessageSubmitted`, partner personal-message submitted/read flags for client emphasis, `decisionRequiresPartnerPersonalMessageRead` retained temporarily as always `false`, and required `affinityIndicators: [] | [{ categoryId, title }]` containing at most three positive shared category snapshots.
  Location is exposed only as required `city` (user-declared free text) and `countryCode` (canonical uppercase ISO 3166-1 alpha-2, e.g. `AR`). These additive response fields come directly from the partner profile; existing response fields and access rules remain unchanged. They do not indicate verified residence or current search location. Coordinates, queue/search location, accuracy, distance and private matchmaking preferences are never included.
- `POST /api/matches/{matchId}/chat-decision`: submit first-chat continuation decision. `APPROVED` is individual and requires both users to move the match to `VISUAL_PHASE`; before persisting `APPROVED`, the backend requires the configured minimum elapsed first-chat time and configured minimum confirmed messages from both participants. Local and dev profiles default to no approval minimums (`0` minutes and `0` messages), the shared default remains 1 minute and 3 messages per participant, and production explicitly defaults to 3 minutes and 3 messages per participant. Too-early approval returns `FIRST_CHAT_APPROVAL_TOO_EARLY`; insufficient bilateral participation returns `FIRST_CHAT_APPROVAL_PARTICIPATION_REQUIRED`. `REJECTED` remains available without those approval prerequisites. `REJECTED` while the counterpart is still pending is unilateral cancellation: it closes the first chat, moves the match to `CHAT_REJECTED`, releases locks and records first-chat unilateral-close reliability when applicable; it does not create an account ban. `REJECTED` after the counterpart already approved persists the final decision pair, finishes the chat as `FIRST_CHAT_DECISION_MISMATCH`, moves the match to `CHAT_REJECTED`, releases locks and does not create cancellation artifacts, penalties, mutual-no-spark reliability rewards or unilateral-close reliability events. Once one participant has approved and the other remains pending, only the pending participant may submit the remaining final decision. If the first-chat deadline already passed, the backend rejects with `CHAT_EXPIRED`; if the inactivity deadline already passed outside decision-only state, it rejects with `CHAT_ABANDONED`.
- `POST /api/matches/{matchId}/visual-decision`: submit visual decision. The current user's visual review disappears after deciding and that user's match lock is released. A repeated identical decision is idempotent; a contradictory decision is rejected. Reading an optional partner personal message is encouraged but is not required before `APPROVED` or `REJECTED`. A rejection is not immediately surfaced to the other participant through Home while their own visual decision is still pending. New decisions after the visual deadline are rejected with `VISUAL_REVIEW_EXPIRED`.
- `PUT /api/matches/{matchId}/personal-messages/me`: store the authenticated user's personal visual-review message while visual content is available. Personal messages are write-once; a second submission returns `409 Conflict` and does not overwrite the first message.
- `GET /api/matches/{matchId}/personal-messages/partner`: get the partner's optional personal message while visual content is available. Opening an existing message persists the requester-specific read timestamp and does not create a reliability event. Denied reads do not mark the message as read. Unread messages remain visible to clients through status fields for visual emphasis, but they do not block visual decisions.

## Chats

- `GET /api/chats/{chatId}`: fetch chat. First-chat responses include `inactivityExpiresAt`; second-chat responses return `inactivityExpiresAt = null`.
- `POST /api/chats/{chatId}/messages`: send a TEXT message as authenticated user. The request accepts legacy `{ "content": "..." }` and additive `clientMessageId` plus nullable `replyTo: { type, targetId }`. A quoted reply requires `clientMessageId`; exact TEXT replay for the same `(chat, sender, clientMessageId)`, normalized content and direct reply target returns the original message before ordinary mutable eligibility checks. Reusing the key with different content, target or message type returns `CHAT_MESSAGE_IDEMPOTENCY_CONFLICT`. `replyTo.type = MESSAGE` may target only the other participant's TEXT or AUDIO message in the same chat. `replyTo.type = GUIDANCE_QUESTION` may target any same-chat `ConversationPromptSnapshot` in a first chat. Invalid, missing or wrong-chat targets return opaque `CHAT_MESSAGE_REPLY_TARGET_NOT_AVAILABLE`. First-chat sends after absolute timeout are rejected with `CHAT_EXPIRED`; sends after inactivity timeout are rejected with `CHAT_ABANDONED`; second-chat sends at or after `timeoutAt` are rejected with `CHAT_EXPIRED` and sends after another due conversation outcome with `SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED`. When that terminal outcome was due but not yet persisted, the send commits it first and returns the `409` after the commit, so a follow-up status read already shows the terminal state. While a `MUTUAL_CANCEL` exit request is `PENDING`, message sends are rejected with `CHAT_MUTUAL_CANCELLATION_PENDING`. In first-chat decision-only state, ordinary sends are rejected with `FIRST_CHAT_DECISION_ONLY`.
- `POST /api/chats/{chatId}/audio-messages`: send an AUDIO message with multipart `file` and required client-generated UUID `clientMessageId`. Optional shallow reply metadata uses `replyToType` plus `replyToTargetId`; both fields must be present together or both omitted. `replyToType` accepts `MESSAGE` or `GUIDANCE_QUESTION`, and target availability follows the same rules as TEXT replies. `clientMessageId`, `replyToType` and `replyToTargetId` are scalar `text/plain` multipart parts; `file` remains the binary audio part. Malformed or partial reply metadata returns `400 CHAT_MESSAGE_INVALID`; a structurally valid but unavailable target returns `409 CHAT_MESSAGE_REPLY_TARGET_NOT_AVAILABLE`. New logical messages return `201 Created`. An exact replay in the shared `(chat, sender, clientMessageId)` namespace with the same accepted audio SHA-256 and the same direct reply target returns the original canonical message with `200 OK` while the chat remains readable, before ordinary mutable eligibility checks. Reusing the key with different audio bytes, direct reply target or message type returns `409 CHAT_MESSAGE_IDEMPOTENCY_CONFLICT`. In first-chat decision-only state, new audio sends are rejected with `FIRST_CHAT_DECISION_ONLY`. Lifecycle rejections match the TEXT endpoint; an already-due deadline is committed before the `409` without uploading the audio.
- `PUT /api/chats/{chatId}/messages/{messageId}/reaction`: persist an irreversible `HEART` reaction on one message sent by the other participant. `HEART` is currently the only supported reaction type, a message can have at most one reaction, and reactions cannot be removed or toggled. A new reaction is allowed only for messages in the caller's latest incoming block: messages from the other participant after the caller's most recent own message strictly before the latest incoming message, through that latest incoming message, ordered by `(sentAt, id)`. Own messages sent after that latest incoming block do not invalidate it; a newer incoming block supersedes a previous unreacted block. Repeating `PUT HEART` on an already-hearted message returns the canonical message even after the message leaves the latest incoming block or the chat becomes read-only. If either participant has blocked the other, replaying a HEART on counterpart audio returns `409 USER_PAIR_BLOCKED`. The original reaction remains stored. HEART replays on text still succeed. New reactions are metadata only: they do not count as conversational activity, update `sentAt`, reset inactivity, extend deadlines, affect reliability/penalties, trigger notifications, alter scheduling/Home state or create chat-message side effects.
- `GET /api/chats/{chatId}/messages`: list messages as an authenticated chat participant. Optional `limit` controls the page size; the default is 200 and the maximum is 500. Without `after`/`afterMessageId`, the endpoint preserves the legacy JSON array response, but it now returns only the most recent bounded page in chronological order. With `after={messageId}` or `afterMessageId={messageId}`, it preserves the incremental wrapper `{ "messages": [...], "hasMore": boolean, "serverTime": "..." }`, returns messages strictly after the cursor ordered by `sentAt ASC, id ASC`, and sets `hasMore=true` when more rows exist beyond the returned page. Every successful participant response, including empty pages, has `X-Reals-Counterpart-Audio-Access: ALLOWED | RESTRICTED` and `Cache-Control: no-store`. The bidirectional block policy determines the value; `RESTRICTED` means clients must retire previously loaded counterpart audio and stop playback. It does not identify who blocked whom. Text and own audio remain readable under the existing chat lifecycle rules. Approved Web origins can read the header through CORS.
- `POST /api/chats/{chatId}/guidance/next-request`: request the next first-chat guided question for the authenticated participant. No body is required. It returns the current user-scoped guidance state after the request. While a `MUTUAL_CANCEL` exit request is `PENDING`, guidance next requests are rejected with `CHAT_MUTUAL_CANCELLATION_PENDING`. In first-chat decision-only state, next requests are rejected with `FIRST_CHAT_DECISION_ONLY`.
- `POST /api/chats/{chatId}/exit-requests`: request mutual cancellation. Returns `201 Created` when a new pending request is created. If the same requester repeats the call while their pending mutual request still exists, returns `200 OK` with the existing request and does not overwrite `reason` or `details`. If the partner already has a pending mutual request for the chat, returns `409 Conflict`. A pending mutual cancellation pauses new messages and first-chat guidance advancement, but message reads, exit-request polling, acceptance, rejection, timeout, unilateral cancellation and safety cancellation remain available. In first-chat decision-only state, new mutual-cancellation requests are rejected with `FIRST_CHAT_DECISION_ONLY`.
- `GET /api/chats/{chatId}/exit-requests`: list exit requests visible to a participant.
- `POST /api/chats/{chatId}/exit-requests/{exitRequestId}/acceptance`: accept mutual cancellation and close the chat without penalty.
- `POST /api/chats/{chatId}/exit-requests/{exitRequestId}/rejection`: reject mutual cancellation and close the chat without penalty.
- `POST /api/chats/{chatId}/exit-requests/{exitRequestId}/timeout`: resolve an unanswered mutual cancellation after the configured timeout and close the chat. If the requester calls this because the responder did not answer in time, the requester is not penalized.
- `POST /api/chats/{chatId}/cancellations`: unilateral cancellation. Closes the first chat and records first-chat unilateral-close reliability when applicable; ordinary cancellation does not create an account ban. In first-chat decision-only state, direct ordinary cancellation is rejected with `FIRST_CHAT_DECISION_ONLY`; submit final `REJECTED`, safety report or manual block instead.
- First-chat ordinary exit endpoints (`exit-requests` creation, `acceptance`, `rejection`, `timeout`, and `cancellations`) return `409 CHAT_ABANDONED` once the first-chat inactivity deadline is due, or `409 CHAT_EXPIRED` once the absolute timeout is due, without persisting anything; the scheduler or the next message write records the lifecycle outcome. A pending mutual cancellation does not pause inactivity.
- `POST /api/chats/{chatId}/safety-cancellations`: safety/report cancellation. Requires non-blank `details`, closes the chat with `ChatEndReason.SAFETY_REPORT`, creates an internal `SafetyReport` in `PENDING` status and returns `penaltyApplied=false`. Optional `blockUser: true` additionally creates or reuses a directional `UserBlock` from reporter to reported with `source = SAFETY_REPORT`; omitted or `false` does not create a permanent block. `ChatExitReason.CHILD_SAFETY_CONCERN` maps explicitly to `SafetyReportReason.CHILD_SAFETY_CONCERN`. Reporting does not automatically penalize or ban the reported participant; penalties are applied only after admin/backoffice review.

Audio messages are part of the same ordered chat-message stream as text, not a separate feed. TEXT and AUDIO share the same `(chat, sender, clientMessageId)` idempotency namespace and the same direct reply-target model. Message DTOs add nullable `clientMessageId`, `messageType` (`TEXT` or `AUDIO`), `audio`, nullable `reactionType` (`HEART` or `null`) and nullable `replyTo`. Text messages keep non-null `content` and `audio = null`; audio messages have `content = null` and `audio = { url, durationMillis, contentType, sizeBytes }`. `replyTo` is a server-derived shallow preview of exactly one direct target; it never includes nested quote chains, target reactions or full target DTOs. MESSAGE previews expose `type`, `targetId`, `senderId`, `messageType` and TEXT content in `previewText` (`previewText = null` for AUDIO targets). GUIDANCE_QUESTION previews expose `type`, the snapshot `targetId` and immutable prompt text in `previewText`, with `senderId = null` and `messageType = null`. Replies never serialize the target's own reply metadata, so reply chains remain shallow. Bucket and object key are never returned. The URL is generated fresh from private S3-compatible storage when the response is serialized and must not be persisted by clients.

The audio MVP accepts actual MPEG-4/M4A audio-only AAC (`mp4a`) uploaded as `audio/mp4`, at most 2 MiB and at most 60,000 ms. Equality belongs to the accepted side: `duration <= 60s` passes and `duration > 60s` fails. Persisted `durationMillis` is rounded up from the MP4 timescale rational value. The backend validates the binary container server-side and rejects empty, malformed/truncated, MIME-spoofed, metadata-only, video-containing, no-audio, missing AAC codec configuration, no-media-payload and unsupported-codec MP4 files. There is no transcription, waveform generation, speech recognition, moderation, voice analysis or transcoding.

Audio creation is feature-flagged. Local profiles and tests enable it. Shared `dev` enables it by default. `prod` enables it by default. An environment can set `CHAT_AUDIO_ENABLED=false` to disable creation of new audio messages. The flag blocks new audio sends only; existing persisted audio remains readable and serialized. `audioPolicy` is advisory UX state exposed on chat-loading/status responses. Stable reasons include `FEATURE_DISABLED`, `CHAT_NOT_WRITABLE`, `GUIDANCE_NOT_AVAILABLE`, `GUIDANCE_REQUIRED`, `LIMIT_REACHED`, `WAITING_FOR_BOTH` and `WAITING_DELAY`; the send transaction remains authoritative.

First-chat guidance is backend-owned for MVP:

- The generic fallback catalog is a static Spanish resource loaded from `first-chat-guided-questions.es.json`; affinity-derived prompts use the active Spanish prompt text from `affinity-questions.es-AR.json` at first-chat initialization time.
- Each first chat has one active question shared by both participants.
- New first chats persist the complete prompt sequence in `conversation_prompt_snapshots` before guidance is initialized. Advancement reads the next persisted `(chatId, ordinal)` row and never rereads affinity answers, affinity prompt text or category titles.
- Affinity prompt selection uses positive `STANDARD` shared-affinity or constructive-contrast conversation signals, sorted by potential, category display order, catalog question order and question id. It takes one per category first, fills from remaining eligible signals second, then fills from the deterministic generic catalog. Affinity prompts appear before generic fallback prompts and source questions are not duplicated.
- Later affinity-answer edits/deletions and later catalog wording changes do not alter active or future prompts in that first chat. Legacy first chats without prompt snapshots keep their persisted active guidance question authoritative and advance with generic deterministic fallback.
- Chat remains free-form. The backend does not semantically evaluate whether a user answered the prompt.
- `guidance.question.id` is the source/catalog question id. `guidance.question.instanceId` is the stable `conversation_prompt_snapshots.id` for this chat instance and is the value clients use for `replyTo.targetId` when quoting a guidance question. Legacy guidance rows without snapshots may return `instanceId = null`.
- A participant must reach `chat.first-chat.guidance.required-participation-score` since the current question was activated before requesting the current `progressionAction`. Ordinary authored TEXT characters count 1 point. Authored TEXT characters directly replying to the current guidance question snapshot count with `chat.first-chat.guidance.direct-question-reply-multiplier`, default 2. Quoted preview text contributes zero, AUDIO contributes zero, replies to partner messages count x1, and replies to historical guidance questions count x1.
- Advancement/completion requires both participants to independently request the current action. The API exposes only `myNextRequested`, `canRequestNext`, `completed`, current question, ordinal, `maxQuestions`, compatibility `requiredCharacters`, `requiredParticipationScore`, `directQuestionReplyMultiplier` and `progressionAction`; it does not expose partner readiness, partner request timestamp or partner score.
- Maximum questions per first chat is `chat.first-chat.guidance.max-questions`, default `3`. When both participants request from a non-final question, the next question activates and request timestamps reset. The final question remains active and incomplete; only after both participants reach score and request `COMPLETE` does the backend set `completedAt`, return `completed = true`, `canRequestNext = false`, `myNextRequested = false` and `progressionAction = null`.
- First-chat audio uses shared guidance progress: `answeredGuidanceQuestions = max(currentQuestionOrdinal - 1, 0)`. Local/test require `1`; dev/prod require `2`; `maxQuestions` remains `3`. Legacy first chats without guidance return `GUIDANCE_NOT_AVAILABLE`. Each participant may create at most one first-chat audio message; an exact idempotent replay of the same audio payload and direct reply target does not consume another slot.
- Question changes are observed through the existing first-chat polling response. There are no guidance chat messages, push notifications, Home actions, reliability events or analytics events.

## Safety Reports

- `POST /api/safety/reports`: create a user safety report and contain the current active interaction/opportunity between the reporter and reported user. Supported contexts are `CHAT`, `VISUAL_PROFILE`, `PERSONAL_MESSAGE` and `PROFILE_PHOTO`. The backend validates that the authenticated reporter and reported user are the two participants in the referenced chat or visual-phase match; `PROFILE_PHOTO` also requires the reported photo to belong to the matched partner. New reports return `201 Created`; duplicate `USER` reports for the same reporter, reported user, context type and context id return `409 Conflict` with `SAFETY_REPORT_ALREADY_EXISTS`. Containment uses `ChatEndReason.SAFETY_REPORT` when a chat is closed. Optional `blockUser: true` additionally creates or reuses a directional `UserBlock` from reporter to reported with `source = SAFETY_REPORT`; omitted or `false` does not create a permanent block.
- `CHILD_SAFETY_CONCERN` is accepted by direct user reports, chat safety cancellations and admin-created reports. It records a broad concern as a normal `PENDING` report; it does not establish a violation and does not automatically create a penalty, ban or permanent block unless `blockUser: true` is supplied on user-facing report requests.
- User-facing report creation uses the safety-report-specific rate-limit rule under `security.rate-limit.safety-report-*`.
- Rate limiting has two single-instance Caffeine stages. Pre-authentication buckets use `pre-auth:{endpoint-group}:ip:{resolved-client-ip}` before Firebase verification with broad dedicated `security.rate-limit.pre-auth-*` quotas; they do not reuse per-user message, photo, provisioning or safety-report quotas. Exactly `POST /api/auth/password-reset` can opt into `security.rate-limit.password-reset-enabled` (default false), with an independent pre-auth IP policy of 10 tokens refilled every 3600 seconds by default. Hosted activation requires verified trusted client-IP resolution; see `docs/security-mvp.md`. Post-authentication buckets use `post-auth:{endpoint-group}:user:{backend-user-id}`, `post-auth:{endpoint-group}:firebase:{firebase-uid}` or `post-auth:{endpoint-group}:local-dev:{dev-user-id}` after authentication and preserve endpoint-specific user quotas. Pre-auth and provisioning share a resolver that uses the socket peer by default and accepts a single numeric `X-Real-IP` only from an explicitly configured direct proxy. See [hosted ingress verification](../security-mvp.md#client-ip-verification-gap-and-activation-prerequisite).

## Admin Safety Reports

All endpoints under `/api/admin/**` require Google + TOTP administrative grants, both UID/email allowlists and verified Web App Check. See [Admin authentication contract](#administrative-authentication) and [operator runbook](../admin-auth.md).

- `GET /api/admin/safety-reports?status=PENDING&source=USER&reportedUserId=...&reporterUserId=...`: list safety reports. `status` defaults to `PENDING`; other filters are optional. Summary DTOs omit report details, verdict notes, raw email and Firebase UID. They include non-null, read-only `priorityReview`, derived as `status == PENDING && reason == CHILD_SAFETY_CONCERN` and never persisted. After filtering, results are ordered by `priorityReview DESC`, then `createdAt DESC`, before the 100-result limit.
- `POST /api/admin/safety-reports`: create an admin safety report. `contextType=USER` creates a general report about the reported user with `contextId = reportedUserId` and no match/chat context. Contextual admin reports can reference chat, visual profile, personal message or profile photo contexts. Admin-created reports are independent `ADMIN` reports that may coexist with a `USER` report for the same reporter, reported user, context type and context id. Admin-created reports do not auto-block, auto-close chats or auto-apply penalties; sanctions are applied only through explicit report confirmation.
- `GET /api/admin/safety-reports/{reportId}`: fetch report detail, reduced reporter/reported user summaries, evidence snapshot, chat messages for review and associated penalty if one exists.
- `POST /api/admin/safety-reports/{reportId}/dismissal`: dismiss a pending report. Body: `{ "notes": "optional notes" }`. Does not create a penalty.
- `POST /api/admin/safety-reports/{reportId}/abusive-dismissal`: dismiss a pending report as abusive or unjustified. Body: `{ "notes": "optional notes" }`. Does not create a safety penalty; when user reliability is enabled, it records an internal reliability event against the reporter.
- `POST /api/admin/safety-reports/{reportId}/penalty`: confirm a pending report and apply a penalty to the reported user. Temporary body: `{ "type": "TEMPORARY_BAN", "durationHours": 24, "reason": "Harassment confirmed", "notes": "optional notes" }`. Permanent body: `{ "type": "PERMANENT_BAN", "reason": "Severe safety violation", "notes": "optional notes" }`.
- `GET /api/admin/profile-photos/review`: list up to 100 current profile photos where `moderationStatus=NEEDS_REVIEW`, ordered by `createdAt ASC`. The response includes `photoId`, `profileId`, `userId`, `displayName`, `position`, `readUrl`, `photoVersion`, `validationStatus`, `moderationStatus`, `isPersonPhoto`, `isFullBody` and `createdAt`. It does not expose storage keys, buckets, email or Firebase UID.
- `POST /api/admin/profile-photos/{photoId}/moderation`: resolve one photo moderation review. Body: `{ "expectedPhotoVersion": 3, "decision": "APPROVED", "notes": "optional notes" }` or `{ "expectedPhotoVersion": 3, "decision": "REJECTED", "notes": "optional notes" }`. `expectedPhotoVersion` must be the `photoVersion` returned by the queue item the admin reviewed. The only supported transitions are `NEEDS_REVIEW -> APPROVED` and `NEEDS_REVIEW -> REJECTED`; stale review snapshots and photos currently in `PENDING`, `APPROVED` or `REJECTED` return `409 PROFILE_PHOTO_MODERATION_REVIEW_NOT_AVAILABLE`. On that conflict, the admin should refresh the queue and review the current photo again. Manual moderation changes only `moderationStatus`; it does not alter `validationStatus`, `isPersonPhoto` or `isFullBody`.

Temporary penalties require positive `durationHours`; permanent penalties reject `durationHours` and have `expiresAt = null`. Confirming a safety report is the sanction point: report creation and dismissal do not ban or contain the reported user. Effective account bans block authenticated Reals access and defensively block matchmaking; creating a penalty removes the user from the queue if already queued. Multiple active rows are resolved as permanent winning over temporary, otherwise the latest temporary `expiresAt` wins. Permanent bans use full operational containment: active matches/chats/connections are closed with ban-specific terminal history, pending scheduling for contained connections is failed, affected engagement locks are released and Home is invalidated for affected users. Temporary bans use selective containment with `requiredUsableUntil = effectiveTemporaryBanExpiresAt + account.ban.temporary-resume-margin-minutes`; the default margin is 30 minutes and equality is preserve. First chats and active second chats always close with `USER_BANNED`; pending visual decisions close only when `requiredUsableUntil > VisualReview.expiresAt`, while already-decided banned participants preserve the visual interaction; scheduling states close only when `requiredUsableUntil > Connection.schedulingExpiresAt`; scheduled and available second chats use `confirmedDateTime + chat.second-chat.entry-window-minutes` as the deadline, not the two-hour chat timeout. Contained administrative closures remain reliability-neutral. The penalty expiration job only normalizes expired temporary rows to inactive; it is not the authority for access at the temporal boundary. Expiry of a temporary ban does not reopen engagements closed by containment.

## Connections And Scheduling

- `GET /api/connections/{connectionId}`: fetch connection.
- `POST /api/connections/{connectionId}/second-chat/join`: explicit authenticated second-chat join. It creates or activates the chat, classifies the caller as `ON_TIME` for `scheduledAt <= now < onTimeUntil` or `LATE` for `onTimeUntil <= now < entryClosesAt`, and returns authoritative attendance and conversation lifecycle state. Repeated joins preserve the original `joinedAt` and classification.
- `GET /api/connections/{connectionId}/second-chat/status`: side-effect-free authoritative second-chat status with `serverTime`, join windows, attendance statuses, no-show compatibility fields, the active generic resolution request, conversation deadlines, cooldowns and read-only terminal metadata. Expired pending no-show and inactivity requests suppress invalid actions and clear `mustRespondToPartner`. An expired pending mutual-completion request is still returned in `activeResolutionRequest` (status `PENDING`, `expiresAt <= serverTime`) but is non-blocking: the partner may request completion, both may claim inactivity when otherwise eligible, and the requester sees `mutualCompletionCooldownUntil = expiresAt + 60s`. Polling does not mutate lifecycle state. Once the second chat exists, the response also includes optional `chatMetadata` (`id`, `matchId`, `connectionId`, `chatType`, `status`, `timeoutAt`, `expiresAt`, `endedAt`, `readOnlyUntil`, same semantics as `GET /api/chats/{chatId}`), projected from the same participant-authorized chat read used for `audioPolicy`, so it adds no extra query. It is omitted before chat materialization and from second-chat mutation responses. The chat is read separately from the attendance view, so the response is not a transactional snapshot; clients keep validating `chatMetadata.id == chatId` and lifecycle consistency.
- `POST /api/connections/{connectionId}/second-chat/no-show-claims`: create an authenticated partner no-show claim after the requester has joined and `onTimeUntil <= now < entryClosesAt`. The persisted countdown is 60 seconds capped at `entryClosesAt`.
- `POST /api/connections/{connectionId}/second-chat/completion-requests`: create a second-chat mutual-completion request after both users joined, `conversationStartedAt + 10 minutes` has arrived and both users have sent at least one message. New requests return `201`; active same-requester replays return `200`; countdown is 60 seconds capped by `timeoutAt`; requester cooldown is 60 seconds after rejection or message cancellation (from `resolvedAt`) or timeout (from `expiresAt`). An expired request is timed out before validation; that timeout commits even when the new request is then rejected (for example `SECOND_CHAT_COMPLETION_REQUEST_COOLDOWN` on a requester retry), and the same `409` code is returned after commit. If a terminal lifecycle outcome is already due when the request arrives (including the absolute timeout at `now >= timeoutAt`), it is committed first and the endpoint returns `200` with the terminal status and no new request. Before B1 the absolute timeout case returned `409 SECOND_CHAT_EXPIRED` without persisting the transition. Clients must not infer a pending request from a 2xx: `201` means a request was created; `200` with `activeResolutionRequest` of the same type and requester means an existing request was replayed; `200` with a non-`ACTIVE` chat status (`chatMetadata`/`endedReason`) and no matching `activeResolutionRequest` means a terminal outcome was reconciled instead; `409` means the action was rejected. The inactivity-claim endpoint follows the same rules.
- `POST /api/connections/{connectionId}/second-chat/completion-requests/{requestId}/decision`: responder accepts or rejects a pending mutual-completion request. Acceptance before `expiresAt` finishes the chat as `FINISHED / SECOND_CHAT_MUTUAL_COMPLETION`; exact expiry times out the request and does not finish the chat.
- `POST /api/connections/{connectionId}/second-chat/inactivity-claims`: latest-message author may claim partner inactivity from `max(lastMessageAt, conversationStartedAt) + 5 minutes` until before `max(lastMessageAt, conversationStartedAt) + 10 minutes`. Countdown is 60 seconds capped by automatic inactivity and absolute timeout; messages before expiry cancel the claim; messages at or after expiry are rejected after terminal inactivity resolution commits. When the call times out an expired mutual-completion request and the claim itself is then rejected, the timeout commits and the usual `409` code is returned after commit.
- `GET /api/connections/{connectionId}/chat`: fetch an already materialized visible second chat for a connection. This GET no longer creates a chat or records attendance. During an open entry window with no chat it returns `SECOND_CHAT_JOIN_REQUIRED`; clients must call the join endpoint.
- `POST /api/connections/{connectionId}/second-chat-dismissal`: hide a finished or non-actionable second-chat next step from the authenticated user's Home. The action is idempotent and returns `{ "dismissed": true }`. It is allowed for read-only/expired/closed second chats and for second-chat windows that already expired without an actionable chat. It returns conflict while the second chat is still actionable.
- `GET /api/connections/{connectionId}/scheduling-snapshot` returns `connection`, `negotiation`, `proposals`, caller-specific `availability` and `serverTime` from one repeatable-read transaction with `Cache-Control: no-store`. During `SCHEDULING_PENDING`, negotiation and availability are null and proposals is empty. Later states, including closed connections, expose the same historical data and participant checks as the individual GETs. Account restrictions still apply. An unrelated caller gets 403. A missing connection or missing post-activation negotiation gets the corresponding existing 404. Reads preserve persisted state at and after the scheduling deadline. Availability includes windows ending exactly at server time, and uses the top-level clock for its own serverTime field.
- `GET /api/connections/{connectionId}/negotiation`: fetch scheduling negotiation. Includes `schedulingExpiresAt` from the parent connection so clients can show a countdown without an extra request.
- `GET /api/connections/{connectionId}/scheduling-availability`: side-effect-free read of the authenticated user's unavailable second-chat windows, excluding the path connection. The response includes `conflictWindowMinutes`, sorted `unavailableWindows` and `serverTime`.
- `POST /api/connections/{connectionId}/proposals`: submit the authenticated user's ordered scheduling proposal list for the expected current round. Body: `{ "expectedRoundNumber": 1, "proposedDateTimes": ["..."] }`, 1 to `scheduling.max-proposals-per-round` future half-hour slots. Each participant may submit at most one ordered list per round. Existing partner proposals in the same round do not make backend submission invalid. Any proposed instant in the configured inclusive conflict window around another confirmed second chat for the submitting user returns `409 SCHEDULING_SLOT_CONFLICT`. Automatic overlap confirmation also returns `409 SCHEDULING_SLOT_CONFLICT` if an effective account ban makes the selected second-chat commitment unavailable for either participant.
- `GET /api/connections/{connectionId}/proposals`: list scheduling proposals.
- `POST /api/connections/{connectionId}/proposals/{proposalId}/acceptance`: accept a pending partner proposal and schedule second chat at the accepted time. The proposal instant must still be strictly in the future at backend acceptance time, outside the configured inclusive conflict window for both participants, and viable for both participants under any effective account ban. Expired proposals return `409 SCHEDULING_PROPOSAL_NOT_AVAILABLE`; slot conflicts or ban-infeasible slots return opaque `409 SCHEDULING_SLOT_CONFLICT` without exposing ban metadata. Expired proposals remain `PENDING`, visible and rejectable.
- `POST /api/connections/{connectionId}/negotiation/rejections`: user explicitly rejects only the partner's pending scheduling proposals for the expected current round. Body: `{ "expectedRoundNumber": 1 }`. A single rejection does not end the round; the round advances only after both users submitted in that round and both lists have been resolved as rejected. On the final permitted round, that second rejection marks the negotiation `FAILED` and closes the connection.

Scheduling mutations after `schedulingExpiresAt` are rejected with
`SCHEDULING_EXPIRED`. The timeout job owns the persistent transition to
`FAILED`/closed when it runs. When user reliability is enabled, scheduling
expiry records `SCHEDULING_EXPIRED_ACTION_PENDING` only for users with
current-round responsibility still pending: no current-round submission, or
current-round partner proposals still `PENDING` for them to resolve.

Second-chat slot conflicts are compared as instants. Only confirmed negotiations
whose connections are still `SECOND_CHAT_SCHEDULED` or
`SECOND_CHAT_AVAILABLE` reserve a slot; the current connection, `SECOND_CHAT`,
`CLOSED` and pending/unconfirmed negotiations do not. With the default
60-minute window, a confirmed start at `20:00` blocks candidate starts from
`19:00` through `21:00`, inclusive, while `18:30` and `21:30` remain valid.

After mutual visual approval the backend creates a connection in
`SCHEDULING_PENDING`. This connection already counts against each participant's
active connection limit, but scheduling endpoints are not actionable until
`SchedulingActivationJob` moves it to `SCHEDULING_PHASE` and initializes the
negotiation. At that point the backend sends one privacy-safe
`SCHEDULING_AVAILABLE` push per participant group per activation job execution.
Notification taps should refresh/open Home for MVP; the payload is generic and
contains only `type=SCHEDULING_AVAILABLE`. Android may need a small follow-up if
it currently assumes `connectionId` or `matchId` are always present on this
notification type. In local profiles, if Home shows only
`SCHEDULING_PREPARING`/`hasPendingSchedulingConnection`, run the local
scheduling activation job before testing scheduling proposal or timeout flows.

Submitting one ordered scheduling proposal list sends
`SCHEDULING_PROPOSALS_RECEIVED` to the partner only, at most once per connection
and round. The visible text does not include participant identity or proposed
times; payload data includes `type`, `connectionId`, `matchId` and
`roundNumber`. If the submission immediately auto-confirms an overlap, the
proposal-received push is skipped.

When scheduling becomes confirmed, either by automatic overlap or explicit
acceptance, the backend sends `SCHEDULING_CONFIRMED` only to the participant who
did not perform the confirming action. The visible text does not include
participant identity or the confirmed time; payload data includes `type`,
`connectionId`, `matchId` and `availableAt`.

## Local Dev Tooling Endpoints

These endpoints are profile-gated tooling for controlled Bruno/manual testing:

- `POST /api/local-dev/matchmaking/process?maxPairsPerRun=10`: manually process queued candidate pairs and start first chats.
- `POST /api/local-dev/jobs/{job}/run`: trigger supported background jobs.
- `POST /api/local-dev/timeouts/...`: move selected deadlines into the past for deterministic timeout testing.
- `POST /api/local-dev/matches/{matchId}/visual-review/make-available-now`: local-dev-only helper that moves an existing pending visual review's availability to server now and rebases its expiration from now. It does not create a review, change match state, decisions or reliability.
- `GET /api/local-dev/user-reliability/{userId}`: inspect the internal user reliability score breakdown and active contributing events without mutating state.

These endpoints execute system-level mutations and jobs. The `/api/local-dev/**`
path name is retained for compatibility and must never be called by the Android
application. In `local-nodb`, `local-postgres` and `local-firebase`, they are
available without authentication. Hosted `dev` requires
`DEV_REMOTE_TOOLING_ENABLED=true` and an administrator Firebase bearer token,
verified Web App Check and `X-Reals-Admin-Grant` bound to that session. Enabling `DEV_REMOTE_TOOLING_PASSWORD_AUTH_ENABLED` also allows password sessions for these tooling routes.
Hosted tooling responses use `Cache-Control: no-store`. In `prod`, the
controllers are absent and the route prefix is explicitly denied.

Supported local job triggers:

- `POST /api/local-dev/jobs/scheduling-activation/run`
- `POST /api/local-dev/jobs/second-chat-reminder/run`
- `POST /api/local-dev/jobs/visual-review-reminder/run`
- `POST /api/local-dev/jobs/second-chat-lifecycle/run`
- `POST /api/local-dev/jobs/chat-timeout/run`
- `POST /api/local-dev/jobs/visual-phase-expiration/run`
- `POST /api/local-dev/jobs/match-expiration/run`
- `POST /api/local-dev/jobs/scheduling-timeout/run`
- `POST /api/local-dev/jobs/inactivity-check/run`
- `POST /api/local-dev/jobs/penalty-expiration/run`
- `POST /api/local-dev/jobs/user-reliability-cleanup/run`
- `POST /api/local-dev/jobs/account-deletion-finalization/run`
- `POST /api/local-dev/jobs/media-cleanup/run`

The second-chat confirmed time can be moved into the past for local testing with:

- `POST /api/local-dev/timeouts/connections/{connectionId}/second-chat-available-now`
- `POST /api/local-dev/timeouts/connections/{connectionId}/second-chat-late-window-now`
- `POST /api/local-dev/timeouts/connections/{connectionId}/second-chat-before-hard-cutoff`
- `POST /api/local-dev/timeouts/connections/{connectionId}/second-chat-past-hard-cutoff`

Second-chat read-only lifecycle can be tested locally with:

- `POST /api/local-dev/jobs/second-chat-lifecycle/run`
- `POST /api/local-dev/timeouts/chats/{chatId}/expire-now` to end the writable window.
- `POST /api/local-dev/timeouts/chats/{chatId}/read-only-expire-now` to end read-only retention.

Second-chat reminder push notifications can be tested locally with:

- `POST /api/local-dev/jobs/second-chat-reminder/run`

Second-chat start push notifications can be tested locally with:

- `POST /api/local-dev/jobs/second-chat-start-notification/run`

Visual-review reminder push notifications can be tested locally with:

- `POST /api/local-dev/jobs/visual-review-reminder/run`

Matchmaking availability notification discovery and due processing can be tested
locally with:

- `POST /api/local-dev/jobs/matchmaking-availability-notification/run`

Deferred scheduling activation can be tested locally with:

- `POST /api/local-dev/jobs/scheduling-activation/run`
- `POST /api/local-dev/timeouts/connections/{connectionId}/scheduling-available-now`

## Error Shape

`GlobalExceptionHandler` returns:

```json
{
  "code": "DOMAIN_CONFLICT",
  "error": "Conflict",
  "message": "..."
}
```

Common mappings:

- `NoSuchElementException`: `404 Not Found`
- `IllegalArgumentException`: `400 Bad Request`
- `IllegalStateException`: `409 Conflict`
- Bean validation failures: `400 Bad Request` with `VALIDATION_ERROR`
- `DomainNotFoundException`: `404 Not Found` with stable domain code
- generic exception: `500 Internal Server Error`

Selected stable frontend-facing domain codes:

- `PROFILE_REQUIRED`: user must create a profile before matchmaking.
- `PROFILE_NOT_ACTIVE`: profile must be activated before matchmaking.
- `ACTIVE_PENALTY`: user cannot enter matchmaking while an effective account ban exists.
- `ACTIVE_MATCH_LIMIT_REACHED`: user has reached the active match limit.
- `ACTIVE_CONNECTION_LIMIT_REACHED`: user has reached the active connection limit.
- `VISUAL_ADVANCEMENT_LIMIT_REACHED`: user has reached the rolling Visual Review advancement cap for starting new matchmaking search.
- `INVALID_SEARCH_LOCATION`: provided matchmaking search location is invalid.
- `PROFILE_ALREADY_EXISTS`: user attempted to create a second profile.
- `PROFILE_NOT_FOUND`: authenticated user or match partner profile was not found.
- `PROFILE_NOT_ACTIVATABLE`: profile cannot be activated from its current status.
- `EMAIL_NOT_VERIFIED`: profile activation, profile-photo upload/replacement, or legacy backend-account linking requires a verified email in the current Firebase ID token.
- `PROFILE_PHOTOS_REQUIRED`: activation requires more profile photos.
- `PROFILE_PERSON_PHOTO_REQUIRED`: activation requires more person photos.
- `PROFILE_FULL_BODY_PHOTO_REQUIRED`: activation requires a full-body photo.
- `PROFILE_PHOTO_LIMIT_REACHED`: profile already has the maximum number of photos.
- `ACCOUNT_PENDING_DELETION`: account/email is still inside the deletion recovery window.
- `ACCOUNT_DELETION_FINALIZED`: account deletion can no longer be recovered.
- `INVALID_PROFILE_BIRTH_DATE`: birth date is invalid for profile creation.
- `INVALID_PROFILE_COUNTRY`: profile `countryCode` is not a known ISO 3166-1 alpha-2 country code from the backend country reference catalog.
- `INVALID_MATCH_FILTERS`: dynamic match filters are internally inconsistent or out of range.
- `PHOTO_POSITION_INVALID`: requested photo position is outside the configured range.
- `PHOTO_POSITION_OCCUPIED`: requested photo position is already used.
- `INVALID_PROFILE_PHOTO`: uploaded profile photo file is invalid.
- `PROFILE_PHOTO_UPLOAD_BUSY`: profile-photo upload/replacement capacity is temporarily exhausted; retry after the response `Retry-After` value.
- `PROFILE_PHOTO_NOT_FOUND`: requested profile photo does not belong to the current profile.
- `USER_NOT_FOUND`: authenticated user id could not be locked for a state-changing operation.
- `CHAT_EXPIRED`: chat action was attempted after the absolute chat deadline.
- `VISUAL_CONTENT_NOT_AVAILABLE`: visual profile or personal-message content is not available for the current match/connection state.
- `CHAT_ABANDONED`: first-chat action was attempted after the inactivity deadline.
- `CHAT_MUTUAL_CANCELLATION_PENDING`: message sending, first-chat guidance advancement or first-chat continuation decision was attempted while a mutual cancellation request is pending.
- `CHAT_MESSAGE_INVALID`: chat message input is malformed or invalid, including partial/malformed AUDIO reply multipart metadata.
- `CHAT_MESSAGE_REPLY_TARGET_NOT_AVAILABLE`: the requested direct reply target is unavailable, including missing/wrong-chat targets, own messages, unsupported message targets or invalid guidance snapshots. The error is intentionally opaque.
- `CHAT_MESSAGE_IDEMPOTENCY_CONFLICT`: the same `(chat, sender, clientMessageId)` was already used with a different normalized TEXT payload, accepted AUDIO SHA-256, direct reply target or message type.
- `FIRST_CHAT_DECISION_ONLY`: ordinary first-chat conversation or exit mutation was attempted while exactly one first-chat participant has approved and the other participant remains pending. Reads, polling, safety/report, manual block and the pending participant's final decision remain available.
- `FIRST_CHAT_APPROVAL_TOO_EARLY`: first-chat approval was attempted before the configured minimum elapsed time.
- `FIRST_CHAT_APPROVAL_PARTICIPATION_REQUIRED`: first-chat approval was attempted before both participants reached the configured confirmed-message threshold.
- `FIRST_CHAT_GUIDANCE_PARTICIPATION_REQUIRED`: the requester has not yet reached the required weighted participation score during the current first-chat guidance question interval.
- `FIRST_CHAT_GUIDANCE_NEXT_ALREADY_REQUESTED`: the requester already requested continuation for the current first-chat guidance question.
- `FIRST_CHAT_GUIDANCE_COMPLETED`: first-chat guidance has already reached its persisted terminal completion state.
- `SCHEDULING_EXPIRED`: scheduling action was attempted after the negotiation deadline.
- `SCHEDULING_PROPOSAL_NOT_AVAILABLE`: scheduling proposal cannot be accepted because it is missing, not pending, from another connection, from an old round or its proposed instant is no longer strictly in the future.
- `SCHEDULING_SLOT_CONFLICT`: a proposed or selected second-chat start is unavailable for scheduling, including conflicts with another confirmed second chat for the same user or an effective account-ban state that makes the commitment non-viable.
- `SCHEDULING_ROUND_CHANGED`: `expectedRoundNumber` does not match the current negotiation round; refresh negotiation and proposals before retrying.
- `SCHEDULING_PARTNER_PROPOSALS_NOT_AVAILABLE`: the expected current round has no pending partner proposal to reject, including retries after proposals were already resolved.
- `VISUAL_REVIEW_EXPIRED`: visual-review action was attempted after the visual deadline.
- `LEGAL_DOCUMENT_NOT_FOUND`: requested legal document type has no current configured document.
- `LEGAL_DOCUMENT_VERSION_NOT_CURRENT`: requested legal document version is not the current configured version.
- `LEGAL_DOCUMENT_ACTION_INVALID`: requested action does not match the configured required action.
- `LEGAL_ACTION_REQUIRED`: protected participation/content write requires current legal document actions before continuing.
- `AUTHENTICITY_VERIFICATION_NOT_CONFIGURED`: profile authenticity verification provider is not configured for this environment.
- `AUTHENTICITY_VERIFICATION_PROVIDER_ERROR`: profile authenticity verification provider failed and fail-on-error is enabled.
- `PROFILE_AUTHENTICITY_VERIFICATION_REQUIRED`: activation requires `authenticityVerificationStatus=VERIFIED`.

## Manual blocking

Exact audio-send replays and existing HEART replays on audio return the canonical message while history is readable. Once the chat is CLOSED, both return `409 CHAT_NOT_AVAILABLE` without a media URL. This also applies if closure is observed while building a participant audio response. If a block is observed while building a response containing counterpart audio, the stale response returns `409 USER_PAIR_BLOCKED`. An audio write may already have committed when response construction encounters a concurrent closure. A retry does not insert a duplicate.

After a block in either direction, ordinary participant initial and incremental chat-message reads omit the counterpart's AUDIO messages. Retained TEXT messages and the caller's own audio remain readable when the chat's existing read policy permits history; CLOSED chats remain unreadable. This applies to first and second chats, including CANCELLED chats and chats already terminated before blocking. The message response schema is unchanged, but clients must tolerate gaps in message history and must not retain earlier audio URLs. Previously issued presigned URLs may remain valid until expiration. Administrative safety evidence is unaffected.

Pagination applies the visibility rule before the limit. An earlier cursor from the same chat still works if that audio message is now hidden. If a block becomes visible after the page is selected and the selected page contains counterpart audio, the server can return `409 USER_PAIR_BLOCKED`. Refresh history to obtain the filtered page. Web's `mergeMessages` and Android's `appendUnique` retain previously received messages. Clients need to remove cached counterpart audio and its playback references when reconciling a block, while preserving text and the caller's audio.

`POST /api/matches/{matchId}/block` requires no body and returns block `id`, `source`, and `createdAt`: `201 Created` for a new directional block and `200 OK` for an idempotent replay. Manual blocking creates no report, penalty, or reliability event. A block in either direction excludes the pair and causes positive progression to fail with `409 USER_PAIR_BLOCKED`. Reads, rejection, exit, cancellation, and safety paths remain available. There is no unblock endpoint in the current MVP.


### Provisioning quota rejection

`POST /api/me/provision` may return 429 when opt-in persistent network quotas
reject a new backend account. Body: `code=ACCOUNT_PROVISIONING_LIMIT_EXCEEDED`,
`error=Too Many Requests`, generic `message`; `Retry-After` is an integer delay
in seconds covering both rolling windows. Preserve the Firebase identity/session
and retry provisioning after the delay; never delete the Firebase user or retry
in a tight loop. Existing accounts/linking do not consume quota. Success body
and 200/201 semantics remain unchanged. See `../security-mvp.md` for boundaries.

## Administrative authentication

All three endpoints require `Authorization: Bearer <Firebase ID token>`, Google sign-in,
an existing active eligible backend user, and `X-Firebase-AppCheck` with a verified allowlisted
Web App ID. X-Reals-Admin-Grant supplies the opaque token on privileged requests and revoke;
it is optional on status and ignored for issuance. All responses use Cache-Control: no-store.
No cookie session or sliding renewal. Ordinary USER authentication is preserved.

| Method/path | Request | Success |
| --- | --- | --- |
| GET /api/admin-auth/status | No body; optional grant header | 200 {configured: boolean, grantValid: boolean} |
| POST /api/admin-auth/verify | JSON {code: string}, exactly six ASCII digits (leading zero preserved) | 200 {grant: string, expiresAt: ISO-8601 UTC string} |
| POST /api/admin-auth/revoke | No body; grant header | 204, empty body; absent/unknown/already revoked grants are idempotent no-ops for eligible callers |

Status does not reveal identities, lockout state, secrets or hashes, and never creates state.
Invalid supplied grants yield grantValid=false on status. Verify requires now < auth_time+300s
(default); use Firebase reauthentication rather than token refresh. Successful verify consumes
one time step. Grant validity is absolute (default 900 seconds); expiry equality is denied.

Errors retain {code,error,message}. Authentication errors use existing Firebase 401 codes
(MISSING_AUTHORIZATION_HEADER, MISSING_BEARER_TOKEN, INVALID_TOKEN, UNSUPPORTED_AUTH_PROVIDER,
AUTH_METHOD_NOT_ALLOWED); AUTHENTICATION_REQUIRED is the security-chain fallback.
App Check enforced-mode errors remain MISSING_APP_CHECK_TOKEN / INVALID_APP_CHECK_TOKEN (401)
and APP_CHECK_VERIFICATION_UNAVAILABLE (503). In monitor/disabled mode unverified admin access
still returns 403 ADMIN_ACCESS_DENIED. Ineligible identity/app/stale Google authentication returns
403 ADMIN_ACCESS_DENIED. Missing factor returns 403 ADMIN_MFA_NOT_CONFIGURED for eligible callers.
Verify invalid, malformed or replayed codes return 400 ADMIN_MFA_INVALID_CODE and count as failures;
threshold/active lockout returns 429 ADMIN_MFA_RATE_LIMITED with Retry-After integer seconds.
Malformed JSON uses existing 400 validation errors. Privileged requests return 403 ADMIN_MFA_REQUIRED
for absent/malformed/forged grants, ADMIN_GRANT_EXPIRED or ADMIN_GRANT_REVOKED for matching stored
grants, and ADMIN_ACCESS_DENIED for context/factor mismatches. After bounded expired-grant cleanup,
removed grants return ADMIN_MFA_REQUIRED. No 409 state conflict is needed.
General network limits may return 429 RATE_LIMIT_EXCEEDED. Existing account deletion and ban errors
remain unchanged. Never display raw server exceptions or persist tokens. Actuator info/metrics
are denied. Enabled hosted Dev tooling uses the same administrative error codes.

Administrative verification infrastructure failures also return 503 ADMIN_AUTHENTICATION_UNAVAILABLE, without raw exception details; retry with backoff.

## Voluntary shared contacts

All operations use the authenticated owner. `GET /api/me/shared-contacts` returns requiredConsentVersion, acceptedConsentVersion, acceptedAt, state, syncedAt, importAvailable and `totalDistinctCount`. Every owner status, including status returned by consent and import operations, reports the exact synchronized distinct telephone count for `SYNCED`, zero for `NOT_CONFIGURED`, and null for `RESYNC_REQUIRED`. Disabling imports preserves the count for a current selection. The count and mutation revision describe the same database snapshot. A null accepted version means no consent. `NOT_CONFIGURED` includes consent accepted without an imported set. `SYNCED` includes an explicitly imported empty set. `RESYNC_REQUIRED` identifies an obsolete imported version.

All shared-contact PUTs require `X-Contact-Revision` containing the opaque `mutationRevision` from owner status. Capture it when the user initiates consent or selects contacts. Missing headers return 428 `CONTACT_REVISION_REQUIRED`. An obsolete revision returns 409 `CONTACT_MUTATION_STALE` for an otherwise authorized write. Refresh status and obtain a fresh user decision before submitting again. DELETE commands unconditionally apply to the current selection and invalidate pending writes, including when already empty.

- `PUT /api/me/shared-contacts/consent` accepts the current integer version for both ranking and disclosure. Login, provider permission and general legal acceptance cannot substitute. A new consent version requires a new selection.
- `PUT /api/me/shared-contacts/selection` accepts a JSON object containing a string array `numbers` and optional ISO region `defaultRegion`. Prefix international entries with +. Supply a region for national numbers, including Argentine domestic mobile prefixes. Mixed-country selections should use international form where the default region is inappropriate. The server validates with libphonenumber 9.0.44 (Apache 2.0), formats E.164 and deduplicates. Digits, ordinary dial punctuation and spaces are accepted. Extensions, letters and unsupported or invalid dial strings reject the entire operation with an aggregate error. Empty selection replaces with zero entries. An identical import with a current revision is free. A retry carrying a superseded revision is rejected even if its contents match.
- `PUT /api/me/shared-contacts/selection/additions` accepts the same body and requires a synchronized selection under current consent and key versions. With current consent, a missing or obsolete synchronization returns 409 `CONTACT_FULL_REPLACEMENT_REQUIRED`. Use full replacement to synchronize first. The response contains owner `status`, raw `submittedCount`, `addedDistinctCount` for newly inserted numbers, and `totalDistinctCount` for the resulting union. The distinct limit applies to that union. Empty and duplicate-only batches preserve the revision, synchronization time, generation and rolling quota. Both import routes share the request bucket and changed-selection quota.
- Consent acceptance returns the updated owner status. Replacement returns that status under `status` together with `submittedCount` and `distinctCount` for the owner's submission. Malformed input returns 400, missing/current-version consent or disabled imports 409, excessive size 413, quota or frequency limits 429. No errors echo entries. Successful changes count over the preceding 24 hours. A timestamp exactly 24 hours old has expired.
- `DELETE /api/me/shared-contacts/selection` removes the selection and retains consent. `DELETE /api/me/shared-contacts/consent` withdraws and removes the selection. Both return 204, including on replay. Both work with import disabled, obsolete consent or exhausted replacement quota.
- `GET /api/matches/{matchId}/chat` optionally returns `sharedContactRange` as ONE_TO_FIVE, SIX_TO_TEN or MORE_THAN_TEN. A null or absent value has one meaning for clients. Omit the indicator. The response is private and non-cacheable. Existing matches never gain a retroactive bucket.

### Targeted chat audio renewal

`GET /api/chats/{chatId}/messages/{messageId}/audio-url` returns `{ "chatId": "uuid", "messageId": "uuid", "url": "read-url" }` for one audio message in a readable participant history. Existing history responses continue to include audio URLs. Success carries `Cache-Control: no-store` and `X-Reals-Counterpart-Audio-Access`. A block in either direction permits own audio with `RESTRICTED` and rejects counterpart audio with `409 USER_PAIR_BLOCKED`. Otherwise the header is `ALLOWED`.

The server checks readability before signing and checks it again alongside account and block restrictions before releasing the result. For FINISHED, EXPIRED and ABANDONED Second Chats, a deadline is required and reads expire at equality with `readOnlyUntil`, even before scheduler cleanup. Reads leave lifecycle state untouched. Chat detail remains a status read. First Chat history keeps its existing lifecycle rules.

Signing uses persisted object coordinates without a storage HEAD. The provider can return a missing-object error at playback. In private storage, retained reads cap the signature lifetime by the remaining deadline and the configured signing duration. A delivered bearer URL can remain usable until its own expiry following a block or account change. Public development-mode URLs have no signature expiry. The response omits expiration metadata because the storage interface returns a URL and supports both modes.

Web adoption is separate. Replace both sessions' playback-triggered full refreshes with single-message renewal. Deduplicate per audio, apply a short cooldown, avoid bursts, skip known-offline requests and respect Retry-After with bounded backoff. Allow one automatic recovery per playback attempt. Keep preventive refresh and the manual renewal button absent. Update only the requested URL and relevant security state. Preserve polling, other playback, drafts, replies and sending. Discard retired session/account/chat/message responses. Apply authoritative restrictions and existing media cleanup immediately, and prevent older ALLOWED responses from undoing newer restrictions. Distinguish connectivity failures from access denial.

## Phone number verification

Optional, owner-only verification accepts Firebase phone sign-in or the verified number associated with a Telegram account. Disabled by default and DEV-only; architecture, security boundary,
key rotation and the Web handoff are in `../phone-verification.md`.

Owner status and successful completion include `publicBadgeEnabled`, `activeMatchBonusMax` and `verifiedPhoneRankingBenefitAvailable`. The ranking flag requires available phone infrastructure and ACTIVE probabilistic verified-phone ranking, independently of verification and opt-in. These describe the available configuration. The maximum is a potential bonus subject to the reliability ceiling. Unavailable benefits return false for both flags and zero for the capacity bonus.

`ProfileResponse` (owner reads and mutations), bootstrap's nullable profile, `FirstChatResponse.partner`, Home partner summaries, and `VisualProfileResponse` include a required boolean `phoneVerified`. It describes the projected user and is false when the badge is disabled or verification is unavailable. The visual-profile route also serves authorized partners after visual approval. Only this boolean is shared. Ordinary participant and visual reveal checks still apply.

Every request uses the ordinary primary credentials (`Authorization: Bearer <primary
Firebase ID token>` from password or Google sign-in, plus `X-Firebase-AppCheck`). A
Firebase phone-authenticated token is never accepted in `Authorization` (`401
UNSUPPORTED_AUTH_PROVIDER`); it is submitted only as `idToken` in the completion body.
Any Firebase token whose verified `firebase.identities` lists a linked `phone` credential is
rejected on every route with `401 AUTH_METHOD_NOT_ALLOWED`, including password or Google
tokens of existing accounts; identities without a linked phone are unaffected.
All responses, including errors, carry `Cache-Control: no-store`. Request bodies are JSON
objects with exactly the listed properties, at most 8192 bytes.

| Method/path | Request | Success |
| --- | --- | --- |
| `GET /api/me/phone-verification` | none | `200` `PhoneVerificationStatus` |
| `POST /api/me/phone-verification/attempts` | `{"phoneNumber": string}` international form (`+` required; spaces, `-`, `.`, `()` allowed) | `201` `PhoneVerificationAttempt` |
| `POST /api/me/phone-verification/attempts/{attemptId}/completion` | `{"idToken": string}` secondary-session Firebase phone ID token | `200` `PhoneVerificationStatus` |
| `POST /api/me/phone-verification/telegram/attempts` | `{}` or `{"phoneNumber": string}` | 201 with UUID `attemptId`, offset timestamps `expiresAt` and `serverTime`, and HTTPS `authorizationUrl` |
| `POST /api/me/phone-verification/telegram/attempts/{attemptId}/completion` | exactly {"code": string, "state": string} | 200 with full owner status |
| `DELETE /api/me/phone-verification` | none | `204`; idempotent; allowed while the feature is disabled |

For Telegram, `{}` takes the number solely from verified provider evidence. Supplying `phoneNumber` binds the attempt to its normalized digest and requires equality at completion. Explicit null, blank strings and additional keys are invalid. A numberless completion for the current number returns 200 and consumes the attempt while preserving the association, provider and verification time. Both forms share replacement authentication, quota and ownership checks.

`supportedCountries` describes Firebase regions. Telegram accepts valid international numbers with a geographic region. For verified Argentine Telegram claims the server validates the mobile form with prefix 9, including when the signed number omits that prefix. For a number-bound Argentine mobile attempt, supply the international mobile form with `+549`. Client-supplied numbers follow ordinary international normalization.

Owner status includes `availableProviders`, an ordered list of startable providers (FIREBASE, TELEGRAM, either alone, or empty). An association can retain a disabled provider. Both Telegram POSTs require primary Firebase authentication and verified App Check. Follow the returned URL, match the pending account and attempt, and submit the callback values once. The code accepts 1-2048 visible ASCII characters and state is 43 base64url characters. On timeout refresh status; start fresh after denial, failed exchange, or reauthentication. Existing error envelope, no-store and Retry-After conventions apply.

`PhoneVerificationStatus`:

```json
{
  "available": true,
  "verified": true,
  "availableProviders": ["FIREBASE"],
  "verifiedPhoneRankingBenefitAvailable": false,
  "publicBadgeEnabled": false,
  "activeMatchBonusMax": 0,
  "provider": "FIREBASE",
  "verifiedAt": "2026-12-01T12:00:00Z",
  "countryCode": "AR",
  "lastDigits": "81",
  "supportedCountries": ["AR"],
  "recentAuthenticationRequired": true,
  "recentAuthenticationMaxAgeSeconds": 300,
  "attemptTtlSeconds": 600
}
```

`available` is false when the feature is disabled, unconfigured in the environment or
failing closed during an HMAC key transition. `provider`, `verifiedAt`, `countryCode` and
`lastDigits` are null when `verified` is false. `recentAuthenticationRequired` is true
when an association exists: replacing or removing it requires the primary `auth_time`
to satisfy `now < auth_time + recentAuthenticationMaxAgeSeconds` (reauthenticate; token
refresh does not update `auth_time`). The GET is side-effect free. A verification never
expires by itself.

`PhoneVerificationAttempt`: `{"attemptId": uuid, "phoneNumber": "+5491123456781",
"countryCode": "AR", "expiresAt": instant, "serverTime": instant}`. Pass `phoneNumber`
unchanged to Firebase `signInWithPhoneNumber`. The attempt is usable while
`now < expiresAt` (expired at equality). Starting a new attempt supersedes any open one.
After recent primary authentication, starting with the account's current normalized number
returns HTTP 409 without consuming attempt quota, superseding an open attempt or changing
the association or its verification time. Start never checks another account's ownership.

Firebase completion derives the number from the verified token; it must match the attempt's
number. The phone token must be fresh: `now < auth_time + 300 s` (default), must not predate
the attempt (`auth_time >= floorToSecond(attempt creation) − 60 s`, default skew; start the
attempt before the phone sign-in), and its Firebase sign-in event must not have been used
before by any account. All time decisions use the server clock read after the account and
attempt locks are acquired. On success the
association is created or replaced atomically and the attempt is consumed.

Errors use `{code, error, message}`; messages never echo numbers or tokens.

| Code | HTTP | Meaning |
| --- | --- | --- |
| `PHONE_VERIFICATION_DISABLED` | 409 | feature disabled (start, completion) |
| `PHONE_VERIFICATION_UNAVAILABLE` | 503 | not configured in this environment, or key-version transition (fail closed) |
| `PHONE_VERIFICATION_INVALID_REQUEST` | 400 | malformed body, extra or missing property, non-string or blank value |
| `PHONE_VERIFICATION_BODY_TOO_LARGE` | 413 | body above the configured limit |
| `PHONE_NUMBER_INVALID` | 400 | not a valid international number |
| `PHONE_NUMBER_UNSUPPORTED_COUNTRY` | 422 | Firebase country outside `supportedCountries`, or Telegram number without a geographic region |
| `PHONE_VERIFICATION_ATTEMPT_NOT_FOUND` | 404 | unknown attempt or another account's attempt |
| `PHONE_VERIFICATION_ATTEMPT_EXPIRED` | 409 | `now >= expiresAt` |
| `PHONE_VERIFICATION_ATTEMPT_STALE` | 409 | attempt completed, superseded, invalidated by removal or account deletion, or created under another key version |
| `PHONE_PROOF_INVALID` | 422 | bad signature/project/issuer/audience, wrong sign-in provider, tenant, missing or invalid `phone_number`/`auth_time`, disabled account, provider time ahead of the server by more than 60 s |
| `PHONE_PROOF_STALE` | 422 | token expired or revoked, `auth_time` too old (including refreshed tokens of an old sign-in), or the sign-in predates the attempt beyond the tolerance |
| `PHONE_PROOF_IDENTITY_REJECTED` | 422 | the Firebase account is not phone-only (linked email/password/Google, email set, number changed) or is a Reals primary identity |
| `PHONE_NUMBER_MISMATCH` | 422 | verified number differs from the attempt's number |
| `PHONE_PROOF_ALREADY_USED` | 409 | this Firebase sign-in event was already consumed |
| `PHONE_NUMBER_ALREADY_VERIFIED` | 409 | requested number is already verified for this account (start only) |
| `PHONE_NUMBER_ALREADY_ASSOCIATED` | 409 | number held by another account (reported only after valid proof; never identifies the account) |
| `PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED` | 403 | replacing or removing an association needs recent primary authentication |
| `PHONE_VERIFICATION_RATE_LIMITED` | 429 | rolling per-account attempt quota (default 10 per 24 h); `Retry-After` integer seconds |
| `PHONE_VERIFICATION_PROVIDER_UNAVAILABLE` | 503 | Firebase temporarily unreachable; retry while the token is fresh |
| `RATE_LIMIT_EXCEEDED` | 429 | request bucket `phone-verification` (POST routes) or generic buckets |
| `ACTIVE_PENALTY` / `USER_NOT_ACTIVE` | 409 | effective ban or inactive account observed under the account lock |

Existing authentication, App Check, deleted-account and ban responses apply unchanged.
Lifecycle: reversible account deletion closes open attempts and keeps the number
reserved; restoration keeps the association; finalized deletion releases it.

## Second-chat lifecycle Web follow-ups (B1)

The backend contract is sufficient for these follow-ups; no field was added. Web changes belong to the Web repository.

- Expired mutual completion: treat `activeResolutionRequest.type == MUTUAL_COMPLETION` with `expiresAt <= serverTime` as expired and non-blocking. Keep the composer writable (the backend accepts the message and times the request out), stop showing the accept/reject prompt to the responder, and show the requester the cooldown from `mutualCompletionCooldownUntil`. Gate the completion and claim actions on the existing backend booleans (`canRequestMutualCompletion`, `canClaimPartnerInactivity`, `mustRespondToPartner`) instead of on whether `activeResolutionRequest` is present.
- There is no general `canWrite` field. Writability is derived from existing fields, compared with `serverTime`: `chatStatus == ACTIVE`, `serverTime < absoluteExpiresAt`, no expired terminal claim, and, when `lastMessageSenderId` is set, `serverTime < inactivityClosesAt`. An expired terminal claim is an `activeResolutionRequest` of type `PARTNER_INACTIVITY`, or an `activeNoShowClaim`, that is still `PENDING` with `expiresAt <= serverTime`. Such a claim normally means a terminal outcome is due and may not be persisted yet: writes are rejected with `SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED` or `SECOND_CHAT_ALREADY_RESOLVED`, and the three action booleans are `false`. The exception is an invalid inactivity claim, whose reference is no longer the requester's latest message; it is cancelled without penalty and the write proceeds. An expired `MUTUAL_COMPLETION` request alone never makes the chat read-only. Initial silence has no dedicated deadline field; when it is due, all three action booleans are `false` and the next write returns the conflict. Treat any lifecycle `409` as a signal to refresh status rather than as a local terminal decision.
- Return to Home after mutual completion: the accepting decision finishes the chat and invalidates both participants' Home in the same transaction. The accepting client can transition immediately from the decision response. The requester learns of it on its next status or Home poll (`chatStatus == FINISHED`), so Web should poll status while a request it created is pending.
- Home reconciliation after a terminal state: every terminal second-chat transition, including the scheduler absolute timeout, bumps both participants' Home status version. Web should refetch Home when `/api/me/home/status` reports a newer version rather than relying on local timers. Between `timeoutAt` and the deadline-lane run (at most about 10s plus run time), Home can still show the chat as available while the chat status already disables writes. This is expected asynchronous persistence, not a Web defect.

Optional additive contract (proposal only, not implemented): an `expired: Boolean` on `activeResolutionRequest`, derived from `expiresAt <= serverTime`, would save clients the timestamp comparison. The existing fields already let clients derive it, so it is deferred until a client needs it.

## Owner matchmaking preferences

GET and PUT `/api/me/matchmaking-preferences` require the primary authenticated owner and normal
App Check. Both return a private, no-store JSON object with booleans `verifiedPhonePreferenceAvailable`, `ownerPhoneVerified` (current qualifying association)
and `preferVerifiedPhone`. The latter is the saved setting, initially false. Availability requires
probabilistic SHADOW or ACTIVE, enabled phone verification, a verifier and compatible key state.

PUT accepts exactly `{"preferVerifiedPhone":true}` or the corresponding false value. Enabling requires a verified owner. When globally available, enabling without verification returns HTTP 409 `PHONE_VERIFICATION_REQUIRED`. Unlinking suspends the saved preference until reverification. Successful and failed replacements preserve it. Missing, extra, duplicate, null or non-boolean fields return 400.
Enabling an unavailable preference returns 409 `VERIFIED_PHONE_PREFERENCE_UNAVAILABLE`. Disabling
remains available. Repeating a valid update returns the authoritative state.

## Favorite song

When disabled, GET still returns the owner's fresh saved song for display and removal. Counterparts see null. Both reads suppress selections aged 30 days or more.

Web can enable search submission whenever `searchAvailable` is true. A simultaneous `MUSIC_DAILY_LIMIT` reason means only cached searches are available on the responding instance until `retryAt`. Submit normally: a normalized exact-query hit uses no provider quota, and a miss returns 429 without an upstream call. Cache expiry or routing to another instance can therefore change the result after GET. With exhausted quota and no live cache entries, or with music disabled, `searchAvailable` is false. Keep direct-link resolution available whenever music is enabled; it uses its own metadata allowance.

The authenticated owner of a DRAFT or ACTIVE profile can use `/api/me/profile/favorite-song`. GET returns enabled, searchAvailable, searchUnavailableReason, retryAt and favoriteSong. Availability is advisory. POST `/search` accepts a single query of 2–100 characters on submit and returns up to ten results. POST `/resolve` accepts a single url of up to 2048 characters. HTTP and HTTPS watch links on youtube.com, www.youtube.com, m.youtube.com and music.youtube.com, shorts on those hosts and youtu.be links normalize to a canonical watch URL. PUT accepts only videoId and returns the validated song. Search, resolve and save require current legal compliance. DELETE returns 204 even when already clear or disabled.

Search returns the first ten eligible candidates in provider order from up to 25 candidates. Search, resolve, save and ordinary refresh require category 10 and a duration of 30 through 1500 seconds inclusive. Resolve and save return 422 SONG_UNAVAILABLE for an out-of-range video. Missing or malformed duration on an otherwise eligible video returns 503 MUSIC_PROVIDER_UNAVAILABLE and preserves the selection.

Resolve, save and search results use the same Song shape. videoId, original title, channelTitle, thumbnailUrl, watchUrl and advisory embeddable are public. Playback availability can vary. The guarded visual-profile endpoint adds nullable favoriteSong. `GET /api/matches/{matchId}/chat` adds optional favoriteSong only for a participant who has made a guidance progression request in an ordinary active First Chat (see the First Chat endpoint). Ordinary profile, Home and other First Chat payloads exclude it.

Malformed requests return 400, missing profiles 404, inactive accounts 403, inactive profiles and competing edits 409, missing or ineligible videos 422. Quota exhaustion and rate limits return 429 with Retry-After. Known daily limits include retryAt at the next Pacific midnight. Disabled, timeout and upstream failure return 503. Search availability and direct resolution use separate search and metadata budgets.
