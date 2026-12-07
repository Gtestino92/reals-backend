# Private media and session isolation assessment, phase 2

> **Classification: historical assessment and remediation evidence.** Findings
> describe the 2026-11-24 baselines below. Since then the backend persists
> `Cache-Control: no-store` on new media and emits
> `X-Reals-Counterpart-Audio-Access`, and both clients consume that signal in
> source (Web `src/auth/api.ts`; Android `ChatRepository.kt`); runtime/device
> validation of the client remediation is not established here. Remaining work
> is owned by
> [security-technical-debt.md §10](security-technical-debt.md#10-private-media-url-expiration-caching-and-leakage-prevention)
> and the [storage operator procedure](storage-r2-configuration.md#rollout-and-existing-objects).

Assessment date: 2026-11-24. Baselines: backend `9a9893380f5afa73adb74606b32cd754edc4abea`, Web `446bc9066efac8df01890dc3fca89fff5334c513`, Android `97827fbb950c69bd58d4ab48f0c5aca280508b3b` (each `origin/development`). This follows [phase 1](authorization-assessment-phase1.md). No production service, real identity, private user object, hosted bucket, or live configuration was accessed. The attached Web `.env.local` was not read or used.

## Confirmed findings at the assessment baseline

| Severity | Finding and reproducible evidence | Boundary |
| --- | --- | --- |
| High | **Blocked counterpart audio remains in loaded Web chat state.** `ChatSession.load` and `SecondChatSession.load` merge authoritative message pages into old state by ID. `mergeMessages` retains IDs omitted by the server. In `postBlockMedia.security.test.ts`, a synthetic full page first includes text, counterpart audio and own audio; the next authoritative full page omits counterpart audio. The old audio remains in both snapshots. The two tests are marked `it.fails` until remediation, and pass only while the specified secure expectation fails. A mounted `MessageAudio` remains playable from its existing URL; it releases the HTMLAudioElement only on unmount or visibility change. Incremental pages cannot by themselves prove absence of earlier rows. | Web in-memory state, first and second chat, playback. The backend's new omission prevents *new issuance* but does not revoke an earlier URL. |
| High | **Blocked counterpart audio remains in loaded Android state.** `ChatMessageCollection.appendUnique` starts with every old message and only overwrites incoming IDs. First and second chat coordinators and `RealsRootViewModel` install later history through this function. An omitted audio item therefore remains in state. `ChatAudioSessionState.playRemoteMessage` accepts its retained URL. This is source-confirmed; a device playback test was not run. | Android memory and playback. |
| Medium | **Private media has no explicit storage cache policy.** `S3StorageService.putObject` sets content type and length but no `Cache-Control` or expiry metadata. In disposable MinIO, a synthetic default object had `Content-Type: text/plain`, no `Cache-Control` response header, and no cache metadata. A test object explicitly uploaded with `Cache-Control: no-store` returned that policy, confirming the local provider can carry it. Browser, CDN and R2 cache behavior remain unverified. | Object metadata and HTTP response; previously fetched bytes can outlive authorization or signature expiry in a cache. |

## Local protections and lifecycle observations

- Compose `minio-init` creates `reals-media` and sets anonymous access to `none`. A separate disposable MinIO container, bucket and synthetic text object confirmed anonymous GET 403, signed GET 200, and signed GET 403 after a 10-second signature expiry. Deleting the object returned 404 for a still-valid signed URL. These checks used no application media or credentials. The storage signer uses `Duration.ofMinutes(signedUrlDurationMinutes)`; local/dev/prod configuration defaults to 15 minutes. Production startup rejects public read mode. Signature expiry is a storage check; sign-out, blocking or suspension do not invalidate an issued bearer URL by themselves.
- Phase 1's backend hardening omits counterpart AUDIO from blocked ordinary history and rejects blocked audio HEART replay before signing. Text, own audio and privileged administrative evidence keep their separate policies. Focused backend tests rechecked this baseline (results below). A block denies new partner visual-photo issuance through the visual access policy. Suspension-related issuance and a race across block commit and response serialization were not exercised here. Deletion removes bytes only after storage deletion actually completes.
- Web signed media is rendered as image or audio URLs without writing them to application localStorage or sessionStorage. The only explicit object URL in chat is the local recorder draft; `AudioComposer` revokes it on replacement/disposal. `MessageAudio` removes its element and source on unmount, and stops on tab hide. Session sign-out clears the account/profile snapshot; identity and ownership transitions have existing abort/retirement controls. A retained mounted chat or browser cache still needs explicit revocation validation. Firebase Auth's configured local/session persistence contains authentication state and is separate from app media persistence.
- No application use of IndexedDB, Cache Storage or service worker registration was found in Web source. This source inventory does not prove the absence of browser HTTP cache or third-party SDK storage. The Web Pages `_headers` sets `Referrer-Policy: strict-origin-when-cross-origin`; media elements use `referrerPolicy="no-referrer"` where inspected. Signed URLs remain bearer capabilities and may appear in browser network tooling.
- Android logging is `BASIC` only for non-production debug builds and redacts Authorization, Cookie, Set-Cookie and App Check headers; production is `NONE`. No Web analytics SDK or explicit media URL console logging was found in reviewed source. Backend exception logging and hosted ingress/storage/CDN/analytics pipelines were not inspected at runtime. No claim of hosted log cleanliness follows from source review.

## Runtime evidence and limitations

| Check | Result |
| --- | --- |
| Disposable MinIO 127.0.0.1:19000, synthetic bucket/object; `mc anonymous set none`; `curl` GET | Anonymous 403; signed 200; expired signed 403; still-valid signature after delete 404. No URL or credential retained in evidence. |
| Default synthetic upload metadata and signed HTTP headers | `Content-Type: text/plain`; no `Cache-Control`. Synthetic `no-store` control object retained metadata. |
| Web `npm run test:focused -- src/chat/postBlockMedia.security.test.ts` | 2 expected failures, test command passed. The assertions describe the secure end state and must become ordinary passing tests with the fix. |
| `node tools/tab-ownership-browser.mjs` with local Vite on 5174 | Inconclusive. First attempt had no Vite listener; second reached the synthetic login fixture but timed out waiting for its active ownership state. No media or account isolation claim follows. |
| `.\mvnw.cmd -o '-Dapi.version=1.44' '-Dtest=S3StorageServiceTest,AuthorizationBoundaryIntegrationTest,BlockedAudioHistoryPostgresIT' test` | 21 passed, zero failed/errors/skipped. Includes 8 authorization HTTP tests, 1 PostgreSQL blocked-history test and 12 storage unit tests. |

The local MinIO run did not fetch application-generated 15-minute URLs through a real authenticated backend, and a 10-second `mc` signature establishes provider behavior rather than the app's exact TTL. No end-to-end Firebase identity, browser disk cache inspection, browser Cache Storage/IndexedDB inventory after authenticated use, device Coil cache replay, CDN/R2 cache header, hosted bucket policy, hosted access log or hosted expiry was tested. Repeat the anonymous/signed/expired/deleted GET matrix against a disposable hosted bucket and synthetic object; inspect sanitized response headers and metadata at every CDN hop. Use two synthetic authenticated accounts in a disposable backend/browser setup to inspect storage and cache across sign-out, account replacement, tab transfer, reload, block and suspension, including playback already in progress. Capture only status codes, policy headers and redacted URL structure.

Android's `ProfilePhotoImageRequests` sets Coil disk and memory keys through `stableProfilePhotoCacheKey`, which strips the signed query and uses photo ID plus path without account identity. Cache reuse after URL renewal is expected from this design; cross-account collision or visible disclosure is a **potential risk**, unverified on a device. Verify cache eviction and account separation with two synthetic identities and photos. The Web browser script's synthetic fixture failure likewise leaves tab transfer behavior unverified in this assessment.

## Remediation order

Backend increment (2026-11-24): successful participant initial and incremental history reads now report `X-Reals-Counterpart-Audio-Access: ALLOWED | RESTRICTED`, including empty pages, with `Cache-Control: no-store`. The signal uses the existing bidirectional block policy after participant authorization and is exposed only to approved Web origins. A second block check after URL resolution rejects a selected counterpart audio page if a block became visible meanwhile. Block creation is irreversible in the current model. A block committing after this final check but before response delivery remains a race; existing signed URLs and already loaded client media remain usable until clients retire them or the URL expires. No broad chat lock was added to read paths. Web, Android, object metadata, signed URL TTLs and hosted infrastructure still require their separate remediation increments.

1. Reconcile authoritative blocked history in both clients: remove only counterpart AUDIO after a complete authoritative snapshot or explicit block state, stop/release its player, reject late reads and URL renewals, and preserve text, own audio and administrative evidence. Cover initial/incremental pages, pagination gaps, overlapping responses, resume, sign-out and identity replacement.
2. The backend now sets `Cache-Control: no-store` on new and replacement photo uploads and audio in both chats. Existing private media needs a separately approved, exclusive maintenance window. Verify hosted delivery and validate browser/Coil cache isolation separately. [Storage rollout and operator procedure](storage-r2-configuration.md#rollout-and-existing-objects)
3. Validate storage/CDN and hosted log redaction in a disposable hosted environment, including the exact 15-minute application signature and issuance after block, deletion and suspension. Consider shorter TTL or revocation mechanisms only with measured UX and infrastructure behavior.

No production remediation was made. The local storage conclusions apply only to the disposable MinIO instance; hosted R2, CDN, ingress and browser/device cache conclusions remain open.

## Backend cache policy verification, 2026-11-25

`PrivateMediaMinioIT` ran against a fresh MinIO RELEASE.2025-09-07T16-13-09Z
container with synthetic bytes. The storage service issued the normal
15-minute GET URL. Anonymous GET returned 403. Signed GET returned 200 with
`audio/mp4` and `Cache-Control: no-store`. Signed byte-range GET returned 206
with the same cache directive. Both bodies matched the expected bytes, and
authenticated SDK HEAD confirmed stored `no-store`. A separate three-second
SDK signature returned 200 before expiry and 403 afterward. Following deletion,
the original application URL returned 404. In the exclusive legacy fixture,
one metadata replacement preserved the key, bytes, size, content type,
disposition and user metadata. A second pass skipped the write.

Run `./mvnw -Dtest=PrivateMediaMinioIT test` with a disposable local Docker
runtime to repeat. Hosted R2 and CDN behavior still require a synthetic
rehearsal before rollout. Client cache isolation, hosted log redaction, and
signed URL revocation remain independent work.
