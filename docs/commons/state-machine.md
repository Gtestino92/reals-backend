# State Machine

Business state transitions must be explicit and validated in services.

## MatchState

Allowed transitions:

- `CHAT_ACTIVE -> VISUAL_PHASE`
- `CHAT_ACTIVE -> CHAT_REJECTED`
- `CHAT_ACTIVE -> EXPIRED`
- `VISUAL_PHASE -> VISUAL_APPROVED`
- `VISUAL_PHASE -> VISUAL_REJECTED`
- `VISUAL_PHASE -> EXPIRED`

`VISUAL_PHASE` starts immediately after mutual positive first-chat resolution.
The associated `VisualReview` may be hidden until its persisted `availableAt`;
this waiting period does not introduce another Match state. During
`VISUAL_PHASE`, visual review actions are allowed only while
`serverNow >= availableAt` and `serverNow < expiresAt`.

Terminal states:

- `CHAT_REJECTED`
- `VISUAL_REJECTED`
- `EXPIRED`

`VISUAL_APPROVED` is terminal for the match flow and leads to connection creation.

## ChatStatus

Allowed transitions:

- `AVAILABLE -> ACTIVE`
- `AVAILABLE -> CANCELLED` only for explicit account-deletion closure
- `AVAILABLE -> CLOSED` only for expired unactivated second-chat cleanup
- `ACTIVE -> FINISHED`
- `ACTIVE -> CANCELLED`
- `ACTIVE -> EXPIRED`
- `ACTIVE -> ABANDONED`
- `EXPIRED -> CLOSED` only for second-chat read-only retention cleanup
- `ABANDONED -> CLOSED` for second-chat no-show read-only retention cleanup

`ACTIVE -> ABANDONED` is the first-chat inactivity closure. It can be applied by
the first-chat lifecycle jobs or by a new text/audio message write.

First-chat terminal precedence is evaluated under the Chat lock from current
state. Each deadline is due when `now >= deadline`: absolute timeout
(`timeoutAt`) and inactivity (`coalesce(lastMessageAt, startedAt) + 5 minutes`,
not applicable while decision-only). The earliest due deadline wins; at equal
instants the absolute timeout wins. `ChatTimeoutJob` and `InactivityCheckJob`
treat their candidate queries as advisory and both apply this canonical outcome,
so a message committed after candidate selection makes the candidate a no-op
(no abandonment, reliability event, audit or match change) and job order never
chooses the terminal reason. A new text or audio message whose deadline is due
commits the outcome and is then rejected with `CHAT_EXPIRED` or `CHAT_ABANDONED`
after the transaction returns. Other First Chat request paths (decisions,
guidance, reactions, ordinary exit actions and reads) validate the same deadlines
without side effects and leave persistence to the scheduler or the next message
write. Ordinary exit actions are mutual-cancellation creation, acceptance,
rejection and client-triggered timeout, plus unilateral cancellation; once
inactivity or the absolute timeout is due they are rejected with
`CHAT_ABANDONED` or `CHAT_EXPIRED` instead of replacing the due outcome with a
cancellation. A pending mutual cancellation does not pause inactivity (only
decision-only mode disables it) and is not resolved automatically. Safety
cancellation is deliberately not gated by inactivity, so an expired ordinary
conversation window never makes safety reporting unavailable; it still requires
an `ACTIVE` chat before the absolute timeout. HTTP writes read the backend clock
only after the Chat lock is granted.

`ChatStatus` remains the operational state. Persisted `ChatEndReason` records
why a chat ended, such as safety report, unilateral cancellation, first-chat
decision mismatch, absolute timeout, inactivity timeout, account deletion or
second-chat read-only cleanup.

Terminal states:

- `FINISHED`
- `CANCELLED`
- `EXPIRED` for first chats; for second chats this is read-only until cleanup
- `ABANDONED` for second-chat no-show with an existing chat; readable until `readOnlyUntil`
- `ABANDONED`
- `CLOSED`

Retained Second Chat history in `FINISHED`, `EXPIRED` or `ABANDONED` is readable only with a persisted deadline and while server time is strictly before `readOnlyUntil`. Equality denies access. Reads enforce this independently of the scheduler, which owns the transition to `CLOSED`.

## ConnectionState

Allowed transitions:

- `SCHEDULING_PENDING -> SCHEDULING_PHASE`
- `SCHEDULING_PENDING -> CLOSED`
- `SCHEDULING_PHASE -> SECOND_CHAT_SCHEDULED`
- `SCHEDULING_PHASE -> CLOSED`
- `SECOND_CHAT_SCHEDULED -> SECOND_CHAT_AVAILABLE`
- `SECOND_CHAT_SCHEDULED -> CLOSED`
- `SECOND_CHAT_AVAILABLE -> SECOND_CHAT`
- `SECOND_CHAT_AVAILABLE -> CLOSED`
- `SECOND_CHAT -> CLOSED`

Terminal state:

- `CLOSED`

## NegotiationStatus

Allowed transitions:

- `PENDING -> CONFIRMED`
- `PENDING -> FAILED`

Terminal states:

- `CONFIRMED`
- `FAILED`

## ProposalStatus

Allowed transitions:

- `PENDING -> ACCEPTED`
- `PENDING -> REJECTED`

Terminal states:

- `ACCEPTED`
- `REJECTED`

## ChatExitRequestStatus

Allowed transitions:

- `PENDING -> ACCEPTED`
- `PENDING -> REJECTED`
- `PENDING -> TIMED_OUT`

Terminal states:

- `ACCEPTED`
- `REJECTED`
- `TIMED_OUT`

All terminal mutual-cancellation resolutions close the chat as `CANCELLED`.
`TIMED_OUT` is client-triggered after the configured mutual cancellation
timeout; it is not a unilateral cancellation and must not penalize the
requester under future scoring semantics.

## First-Chat Decision Boundary

While both first-chat decisions are `PENDING`, ordinary conversation, mutual
cancellation, unilateral cancellation, safety report and manual block follow the
normal first-chat rules. Once one participant persists `APPROVED` and the other
participant remains `PENDING`, the active first chat is in decision-only mode:
reads, polling, safety/report and manual block remain available for both
participants, but ordinary text/audio send, guidance advancement, new mutual
cancellation and direct unilateral cancellation are rejected for both
participants with `FIRST_CHAT_DECISION_ONLY`. Only the unresolved participant
can submit the remaining final `APPROVED` or `REJECTED`; the already-decided
participant cannot replace their persisted decision. Decision-only mode disables
first-chat inactivity timeout and exposes no `inactivityExpiresAt`; the original
absolute `timeoutAt` continues to apply.

If the unresolved participant submits `REJECTED`, the backend persists that
decision and closes the completed decision process as
`FINISHED / FIRST_CHAT_DECISION_MISMATCH`; the match moves to `CHAT_REJECTED`
and match locks are released. This is not `MUTUAL_CANCEL` or
`UNILATERAL_CANCEL`, creates no cancellation request and creates no ordinary
cancellation penalty.

## Lock Behavior

- Match creation creates `MATCH` locks for both users.
- Chat rejection or match expiration deletes `MATCH` locks for both users.
- A visual decision deletes the deciding user's `MATCH` lock immediately.
- Mutual visual approval creates a `SCHEDULING_PENDING` connection and `CONNECTION` locks immediately. This pending connection counts against connection capacity even though it is not actionable in Home `nextSteps`.
- Visual rejection closes the match and releases any remaining `MATCH` locks after both users decide or visual phase expiration handles the match.
- Connection closure deletes `CONNECTION` locks.
- Account deletion closes active visible chats, rejects in-progress match phases, closes active connections, fails pending scheduling negotiations, deletes the deleted user's locks and moves the profile back to `DRAFT` while preserving historical rows. Reactivation restores the user account only; it does not reopen prior engagements.

State transitions and lock changes should stay coupled in service methods.

Capacity limits gate admission to new matchmaking opportunities; they are not
lifecycle transition guards for engagements that already exist. Match capacity
limits new Match creation. The Visual Advancement Cap limits future matchmaking
from recent `VisualReview.createdAt` throughput. Connection capacity limits
future matchmaking from active `CONNECTION` locks. Existing engagements may
temporarily take counts above current limits while progressing, and that
overshoot is valid until engagements terminate and release capacity.

## Block containment

- `CHAT_ACTIVE -> CHAT_REJECTED`; an active first chat becomes `CANCELLED / USER_BLOCK`.
- `VISUAL_PHASE -> VISUAL_REJECTED`; visual decisions are unchanged.
- Every active Connection state transitions to `CLOSED`.
- An `AVAILABLE` or `ACTIVE` second chat becomes `CANCELLED / USER_BLOCK`; terminal chat history is unchanged.

Existing rejection and closure operations release locks. Positive transitions are guarded by pair-wide `USER_PAIR_BLOCKED`; cleanup, rejection, exit, safety, and read paths remain available.

Scheduling mutations (`addProposals`, `acceptProposal`, partner proposal
rejection and scheduling expiration) serialize on the `ScheduleNegotiation` row
for the connection before reading or mutating current-round proposal state.
Clients include `expectedRoundNumber` for proposal submission and partner
proposal rejection; stale mutations return `SCHEDULING_ROUND_CHANGED` instead
of being silently applied to a newer round. Rejecting partner proposals marks
only the partner's pending proposals `REJECTED`. The scheduling round remains
`PENDING` until both users have submitted in that round and no current-round
proposal remains `PENDING`; then the backend opens the next round or fails the
negotiation and closes the connection on the final configured round.
Proposal instants can pass while their rows remain `PENDING`. The backend does
not automatically reject those rows or advance the round. Explicit acceptance
returns `SCHEDULING_PROPOSAL_NOT_AVAILABLE` when the proposal instant is not
strictly in the future, and overlap auto-confirm ignores expired overlapping
instants while still considering future overlaps.

Scheduling slot conflict checks compare instants against a symmetric inclusive
window around confirmed second-chat starts on other connections for the same
users. Only `SECOND_CHAT_SCHEDULED` and `SECOND_CHAT_AVAILABLE` reserve slots.
Confirmation paths lock both participant user rows in deterministic UUID order
before checking other confirmed negotiations, effective account-ban viability
for both participants and before mutating proposal or negotiation status. An
effective permanent ban makes a second-chat slot non-confirmable. An effective
temporary ban requires the candidate start plus the configured entry window to
be at least the configured temporary-ban resume margin after the effective
expiry; equality remains confirmable.


## Second Chat

Connection creation writes both participant locks inside the creation transaction. Match replay and scheduling never insert locks on an existing Connection. The locked conversational or attendance transition releases only its Connection's locks and invalidates both Home projections in the same transaction. Admission sees capacity after commit. Retention cleanup can safely repeat the scoped deletion. Read-only cards remain visible under the participant access policy and contribute zero to the Home active count.

Attendance keeps its Connection-first locking order. Conversation and absolute-timeout handlers serialize on the Chat row and delete locks by engagement type and Connection ID without taking a Connection write lock. Cleanup reads the owning ID, then locks Connection and Chat before rechecking the retention deadline. Request-triggered resolutions return their typed rejection so the lifecycle transaction can commit before HTTP conflict mapping.

For older DEV fixtures, a `CONNECTION` lock whose `engagement_id` joins to a `SECOND_CHAT` Connection with a matching terminal Second Chat and populated `ended_at` consumes a stale slot. Use fresh fixtures when testing admission. No startup repair is required.

Second-chat entry and conversation lifecycle are server-authoritative. Explicit join records attendance; mutual completion, partner inactivity, initial silence, absolute timeout and read-only cleanup are owned by `SecondChatLifecycleJob` and request-triggered lifecycle services. Ordinary mutual/unilateral cancellation is not available for second chats.

Terminal precedence for an `ACTIVE` second chat is evaluated under the Chat lock by every entry point (scheduler candidates, messages, mutual-completion requests and decisions, inactivity claims). Candidate deadlines are due when `now >= deadline`: expired pending partner-inactivity claim (`expiresAt`), initial silence (`conversationStartedAt + 10 minutes` with no message), automatic partner inactivity (`max(lastMessageAt, conversationStartedAt) + 10 minutes`) and absolute timeout (`timeoutAt`). The earliest due deadline wins, so a delayed or backlogged scheduler cannot replace an earlier neutral absolute timeout with an inactivity or silence penalty, or the reverse. At equal instants conversation outcomes precede the neutral absolute timeout. The expired-claim and expired-completion scheduler processors go through the same resolver, so an expired claim never wins over an earlier automatic inactivity or absolute timeout merely because its lane ran first. An expired inactivity claim that is no longer valid (its reference is missing or is not the requester's latest message) is cancelled without penalty and the next due outcome is evaluated; if none is due the chat stays writable. A still-pending conversation request whose chat already ended through another path (for example a safety cancellation) is settled by its processor without penalty, audit or Home invalidation so it is not selected again.

When a terminal outcome wins, a pending mutual-completion request is settled against the winning business deadline, not against the processing time: it is `TIMED_OUT` when its `expiresAt` is at or before the terminal deadline (it genuinely expired first; at the same instant the non-terminal expiry is applied before the terminal outcome) and `CANCELLED` when it was still live at the terminal deadline. Example: automatic inactivity due at 18:10:00, request expiring at 18:10:30, processing at 18:10:35 resolves the inactivity and cancels the request. A pending partner-inactivity claim that did not win is cancelled. The absolute timeout sets `EXPIRED / ABSOLUTE_TIMEOUT`, settles a pending mutual-completion request, cancels a pending inactivity claim, records `CHAT_ENDED`, releases the connection's engagement locks and invalidates both participants' Home in the same transaction, like every other terminal conversation outcome.

A mutual-completion request at or after `expiresAt` is non-terminal and non-blocking: the chat stays `ACTIVE`, and every mutation path marks it `TIMED_OUT` before validating the requested action (a message at exact expiry is accepted). The requester cooldown is measured from `expiresAt` for `TIMED_OUT` requests and from `resolvedAt` for `REJECTED` and `CANCELLED` ones, so the cooldown does not depend on when the timeout was persisted. Status reads apply the same rule without mutating: the persisted request is still returned as `activeResolutionRequest`, but it no longer suppresses other actions and the requester's `mutualCompletionCooldownUntil` is `expiresAt + cooldown` immediately.

HTTP writes (messages, reactions, mutual-completion requests and decisions, partner-inactivity claims) read the authoritative backend clock only after the Chat lock is granted, so an action that waited for the lock across a deadline is evaluated, stamped and answered at the time it actually obtained the lock. Scheduler jobs instead pass one run-start time as a conservative cutoff: it can only defer a due outcome to the next run, never apply one early, and every candidate is still revalidated under the lock. An expired mutual-completion request settled by a request-side action (`TIMED_OUT`, metric and Home invalidation) commits even when the requested action is then rejected, for example a requester retry during the cooldown or an ineligible inactivity claim: the service returns a typed rejection and the endpoint maps it to the same `409` code after commit. A rejected action never settles a live request, and the cooldown remains anchored to `expiresAt` however late the settlement is processed.

Text and audio chat messages are both conversational messages for lifecycle purposes. Under the chat lock and after the idempotent replay check, a new message reads the authoritative clock, resolves already-due terminal outcomes (committing them and returning a typed rejection mapped to an HTTP conflict after commit), then validates the write itself (join requirement, decision-only, pending mutual cancellation, audio policy, reply target). Only if every check passes does it time out or cancel the pending mutual-completion request, cancel a live partner-inactivity claim and update conversational activity. The audio preflight stays side-effect free; when it reports a deadline conflict, the audio endpoint commits the due outcome in a separate short locked transaction without uploading, then returns the conflict. Idempotent TEXT or AUDIO replay for an already-persisted `(chat, sender, clientMessageId)` returns the canonical message before ordinary mutable eligibility checks only when the semantic payload matches, including message type and direct reply target. TEXT equality uses normalized content plus direct target; AUDIO equality uses accepted audio SHA-256 plus direct target. Reusing the key with a different semantic payload returns `CHAT_MESSAGE_IDEMPOTENCY_CONFLICT`, while an exact replay can be retried after the chat later becomes terminal without reapplying activity side effects.

Message `HEART` reactions are metadata, not lifecycle transitions. A new reaction reuses the chat write lock and a side-effect-free writable-state validation at the request clock (a due terminal deadline rejects the reaction without persisting the outcome, which stays owned by the scheduler or the next message), but it does not create a message, update conversational activity, reset inactivity, extend deadlines, cancel pending second-chat requests, produce reliability/penalty effects or advance first-chat/second-chat state. Already-persisted reactions remain visible in read-only states for as long as the underlying `chat_messages` row is retained.

## Shared-contact participation

Consent and synchronization belong to the user. Reads derive the state without changing it.

| Operation | Result after commit |
| --- | --- |
| Accept current feature version | NOT_CONFIGURED with consent until a selection is imported. Reaccepting the same version preserves state. |
| Replace under current consent | SYNCED, including an empty set. An identical import with a current mutation revision preserves the timestamp and both revisions. |
| Add to a current SYNCED selection | SYNCED with the union. A changed union advances the owner revision and synchronization time once, consumes one quota slot and preserves generation. An unchanged union preserves all four. Other states require full replacement after current consent. |
| Active key or required consent version changes | A previously synchronized owner sees RESYNC_REQUIRED. Both ranking and disclosure require current versions. |
| Remove selection | NOT_CONFIGURED with existing consent. |
| Withdraw or delete account | NOT_CONFIGURED without consent. Recovery starts in the same state. |

Overwriting a selection with a strict superset preserves existing match buckets. Removing any entry, including replacing with the empty set, retires the old generation. Reimport after rotation or fresh consent cannot restore prior snapshots.
