package com.reals.backend.service.phone

import com.reals.backend.service.HomeStateInvalidationService
import com.reals.backend.config.MatchmakingRankingProperties
import com.reals.backend.config.PhoneVerificationProperties
import com.reals.backend.config.SharedContactsProperties
import com.reals.backend.repository.PhoneAssociationRow
import com.reals.backend.repository.PhoneAttemptOutcome
import com.reals.backend.repository.PhoneVerificationRepository
import com.reals.backend.repository.UserRepository
import com.reals.backend.service.PenaltyService
import com.reals.backend.service.UserService
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import org.springframework.beans.factory.ObjectProvider
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Owner-only phone possession verification.
 *
 * Lock order on every write path: the owner's `users` row (PESSIMISTIC_WRITE), then the attempt row.
 * Account deletion and finalization take the same `users` row lock first. Provider network calls run
 * before the transaction; all mutable state is revalidated under the lock. Uniqueness of numbers and
 * provider authentication events is backed by PostgreSQL constraints.
 *
 * Time boundaries (backend clock, `now`, read after the aggregate and attempt locks are held, so a request
 * that waited for a lock is judged at the time it actually decides and mutates):
 * - attempt usable while `now < expires_at`; expired at equality;
 * - provider proof fresh while `now < auth_time + proofMaxAge` and `auth_time <= now + proofClockSkew`;
 * - provider proof not older than its attempt: `auth_time >= floorToSecond(attempt.created_at) - proofClockSkew`
 *   (Firebase `auth_time` is truncated to whole seconds; the skew bounds provider clock lag);
 * - primary authentication recent while `now < auth_time + recentAuthenticationMaxAge`;
 * - rolling attempt quota counts attempts with `created_at > now - 24h`.
 */
@Service
class PhoneVerificationService(
    private val homeInvalidation: HomeStateInvalidationService,
    private val ranking: MatchmakingRankingProperties,
    private val properties: PhoneVerificationProperties,
    private val sharedContacts: SharedContactsProperties,
    private val repository: PhoneVerificationRepository,
    private val numbers: PhoneNumberPolicy,
    private val users: UserService,
    private val userRepository: UserRepository,
    private val penalties: PenaltyService,
    private val verifiers: ObjectProvider<PhoneProofVerifier>,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager
) {
    private val transactions = TransactionTemplate(transactionManager)
    private val readOnly = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    /** Side-effect free. */
    fun status(userId: UUID): PhoneVerificationStatus = readOnly.execute {
        val association = repository.findAssociation(userId)
        toStatus(association, available = featureAvailable(repository.keyStateVersion()))
    }!!

    fun start(userId: UUID, primary: PrimaryAuthentication, rawPhoneNumber: String): PhoneVerificationAttemptStarted {
        requireEnabled()
        if (verifiers.ifAvailable == null) throw PhoneVerificationError.unavailable()
        val number = numbers.normalize(rawPhoneNumber) ?: throw PhoneVerificationError.invalidNumber()
        if (!numbers.supported(number)) throw PhoneVerificationError.unsupportedCountry()

        return transactions.execute {
            users.lockActiveUserOrThrow(userId, "Phone verification")
            val now = clock.instant()
            val nowAt = now.atUtc()
            requireNotBanned(userId, nowAt)
            requireCompatibleKeyState(repository.keyStateVersion())
            val current = repository.findAssociation(userId)
            if (current != null && !recentlyAuthenticated(primary, now)) {
                throw PhoneVerificationError.recentAuthenticationRequired()
            }
            val digest = numbers.digest(number)
            if (current != null && digest.contentEquals(current.phoneDigest)) {
                throw PhoneVerificationError.alreadyVerified()
            }
            val usage = repository.attemptUsageSince(userId, nowAt.minus(QUOTA_WINDOW))
            if (usage.count >= properties.dailyAttempts) {
                val reopensAt = (usage.oldestCreatedAt ?: nowAt).plus(QUOTA_WINDOW).toInstant()
                throw PhoneVerificationError.rateLimited(retryAfterSeconds(now, reopensAt))
            }

            // A newer attempt supersedes every open one, so a stale attempt can never overwrite newer intent.
            repository.closeOpenAttempts(userId, PhoneAttemptOutcome.SUPERSEDED, nowAt)
            val attemptId = UUID.randomUUID()
            val expiresAt = nowAt.plus(properties.attemptTtl)
            repository.insertAttempt(attemptId, userId, digest, sharedContacts.keyVersion, nowAt, expiresAt)
            cleanup(nowAt)
            PhoneVerificationAttemptStarted(attemptId, number.e164, number.regionCode, expiresAt, nowAt)
        }!!
    }

    fun complete(userId: UUID, primary: PrimaryAuthentication, attemptId: UUID, proof: String): PhoneVerificationStatus {
        requireEnabled()
        val verifier = verifiers.ifAvailable ?: throw PhoneVerificationError.unavailable()
        // Cheap unlocked precheck avoids provider calls for attempts that can never complete.
        validateAttempt(repository.findAttempt(attemptId), userId, clock.instant())

        // Provider network calls: outside any transaction and lock.
        val possession = verifier.verify(proof)

        return transactions.execute { completeLocked(userId, primary, attemptId, possession) }!!
    }

    fun remove(userId: UUID, primary: PrimaryAuthentication) {
        transactions.executeWithoutResult {
            users.lockActiveUserOrThrow(userId, "Remove verified phone number")
            val now = clock.instant()
            if (repository.findAssociation(userId) != null) {
                if (!recentlyAuthenticated(primary, now)) throw PhoneVerificationError.recentAuthenticationRequired()
                repository.deleteAssociation(userId)
                invalidateCapacity(userId)
            }
            // Pending attempts could otherwise restore the removed association.
            repository.closeOpenAttempts(userId, PhoneAttemptOutcome.REMOVED, now.atUtc())
        }
    }

    private fun completeLocked(
        userId: UUID,
        primary: PrimaryAuthentication,
        attemptId: UUID,
        possession: VerifiedPhonePossession
    ): PhoneVerificationStatus {
        // Lock order: users row, then attempt row. The authoritative time is read only once both are held.
        users.lockActiveUserOrThrow(userId, "Phone verification")
        val attempt = repository.lockAttempt(attemptId)
        val now = clock.instant()
        val nowAt = now.atUtc()
        requireNotBanned(userId, nowAt)
        validateAttempt(attempt, userId, now)
        attempt!!
        requireCompatibleKeyState(repository.keyStateVersion())

        if (possession.authenticatedAt.isAfter(now.plus(properties.proofClockSkew))) throw PhoneVerificationError.proofInvalid()
        if (!now.isBefore(possession.authenticatedAt.plus(properties.proofMaxAge))) throw PhoneVerificationError.proofStale()
        // A phone sign-in completed before this attempt existed is not evidence for it (not a cryptographic binding).
        if (possession.authenticatedAt.isBefore(earliestAcceptedAuthentication(attempt.createdAt.toInstant()))) {
            throw PhoneVerificationError.proofStale()
        }

        val number = numbers.normalize(possession.phoneNumber) ?: throw PhoneVerificationError.proofInvalid()
        if (!numbers.supported(number)) throw PhoneVerificationError.unsupportedCountry()
        val digest = numbers.digest(number)
        if (!digest.contentEquals(attempt.phoneDigest)) throw PhoneVerificationError.numberMismatch()

        // The auxiliary phone identity must never be (or have become) a primary Reals identity.
        if (possession.provider == PhoneVerificationProvider.FIREBASE &&
            userRepository.findByFirebaseUid(possession.providerSubject) != null
        ) {
            throw PhoneVerificationError.proofIdentityRejected()
        }

        val current = repository.findAssociation(userId)
        if (current != null && !recentlyAuthenticated(primary, now)) throw PhoneVerificationError.recentAuthenticationRequired()
        val owner = repository.findAssociationOwner(digest)
        if (owner != null && owner != userId) throw PhoneVerificationError.alreadyAssociated()

        // Mutations. Any rejection below rolls the whole transaction back; nothing needs to survive it.
        requireCompatibleKeyState(repository.ensureKeyState(sharedContacts.keyVersion))
        val retainUntil = possession.authenticatedAt.plus(properties.proofMaxAge).plus(REPLAY_RETENTION_MARGIN).atUtc()
        if (!repository.recordProofEvent(possession.eventKey, retainUntil)) throw PhoneVerificationError.proofAlreadyUsed()
        try {
            repository.deleteAssociation(userId)
            repository.insertAssociation(
                userId = userId,
                phoneDigest = digest,
                keyVersion = sharedContacts.keyVersion,
                provider = possession.provider.name,
                regionCode = number.regionCode,
                lastDigits = number.lastDigits,
                verifiedAt = nowAt
            )
        } catch (ex: DataIntegrityViolationException) {
            // Do not log or chain: PostgreSQL constraint details can include the digest.
            throw if (sqlState(ex) == FOREIGN_KEY_VIOLATION) PhoneVerificationError.unavailable()
            else PhoneVerificationError.alreadyAssociated()
        }
        check(repository.closeAttempt(attemptId, PhoneAttemptOutcome.COMPLETED, nowAt) == 1)
        cleanup(nowAt)
        if (current == null) invalidateCapacity(userId)
        return toStatus(repository.findAssociation(userId), available = true)
    }

    private fun invalidateCapacity(userId: UUID) {
        if (properties.enabled && properties.activeMatchBonusMax > 0) homeInvalidation.bump(userId, "phone_capacity_changed")
    }

    private fun validateAttempt(attempt: com.reals.backend.repository.PhoneVerificationAttemptRow?, userId: UUID, now: Instant) {
        if (attempt == null || attempt.userId != userId) throw PhoneVerificationError.attemptNotFound()
        if (!attempt.open || attempt.keyVersion != sharedContacts.keyVersion) throw PhoneVerificationError.attemptStale()
        if (!now.isBefore(attempt.expiresAt.toInstant())) throw PhoneVerificationError.attemptExpired()
    }

    /**
     * Firebase `auth_time` is truncated to whole seconds, so an authentication at or after `createdAt` has
     * `auth_time >= floorToSecond(createdAt)`; `proofClockSkew` additionally tolerates a provider clock behind ours.
     */
    internal fun earliestAcceptedAuthentication(attemptCreatedAt: Instant): Instant =
        attemptCreatedAt.truncatedTo(ChronoUnit.SECONDS).minus(properties.proofClockSkew)

    /** Call only while holding the user-row lock, with a time read after acquiring it. */
    private fun requireNotBanned(userId: UUID, now: OffsetDateTime) {
        if (penalties.resolveEffectiveBan(userId, now) != null) {
            throw DomainConflictException(DomainErrorCode.ACTIVE_PENALTY, "Phone verification is unavailable while an account ban is effective")
        }
    }

    private fun recentlyAuthenticated(primary: PrimaryAuthentication, now: Instant): Boolean {
        val authTime = primary.authTime ?: return false
        return now.isBefore(authTime.plus(properties.recentAuthenticationMaxAge))
    }

    private fun requireEnabled() {
        if (!properties.enabled) throw PhoneVerificationError.disabled()
    }

    /**
     * Fail closed while stored associations use another HMAC key version: their digests cannot be compared
     * with digests under the configured key, so accepting new associations could duplicate ownership.
     */
    private fun requireCompatibleKeyState(storedVersion: Int?) {
        if (storedVersion != null && storedVersion != sharedContacts.keyVersion) throw PhoneVerificationError.unavailable()
    }

    fun available() = properties.enabled && featureAvailable(repository.keyStateVersion())

    private fun featureAvailable(storedVersion: Int?): Boolean =
        properties.enabled && verifiers.ifAvailable != null && (storedVersion == null || storedVersion == sharedContacts.keyVersion)

    private fun cleanup(now: OffsetDateTime) =
        repository.cleanup(now, now.minus(QUOTA_WINDOW), properties.cleanupBatchSize)

    private fun toStatus(association: PhoneAssociationRow?, available: Boolean) = PhoneVerificationStatus(
        available = available,
        verifiedPhoneRankingBenefitAvailable = ranking.offersVerifiedPhoneBenefit(available),
        publicBadgeEnabled = available && properties.publicBadgeEnabled,
        activeMatchBonusMax = if (available) properties.activeMatchBonusMax else 0,
        verified = association != null,
        provider = association?.let { PhoneVerificationProvider.valueOf(it.provider) },
        verifiedAt = association?.verifiedAt?.withOffsetSameInstant(ZoneOffset.UTC),
        countryCode = association?.regionCode,
        lastDigits = association?.lastDigits,
        supportedCountries = properties.supportedRegions.sorted(),
        recentAuthenticationRequired = association != null,
        recentAuthenticationMaxAgeSeconds = properties.recentAuthenticationMaxAge.seconds,
        attemptTtlSeconds = properties.attemptTtl.seconds
    )

    private fun retryAfterSeconds(now: Instant, reopensAt: Instant): Long =
        maxOf(1L, Duration.between(now, reopensAt).let { it.seconds + if (it.nano > 0) 1 else 0 })

    private fun sqlState(ex: DataIntegrityViolationException): String? =
        generateSequence(ex as Throwable) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState

    private fun Instant.atUtc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

    private companion object {
        val QUOTA_WINDOW: Duration = Duration.ofHours(24)
        /** Extra replay-record retention covering clock differences between backend instances. */
        val REPLAY_RETENTION_MARGIN: Duration = Duration.ofMinutes(10)
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
