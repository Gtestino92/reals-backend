package com.reals.backend.service.phone

import com.reals.backend.config.PhoneVerificationProperties
import com.reals.backend.config.SharedContactsProperties
import org.springframework.beans.factory.ObjectProvider
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class PhoneVerificationBenefits(
    private val properties: PhoneVerificationProperties,
    private val sharedContacts: SharedContactsProperties,
    private val verifiers: ObjectProvider<PhoneProofVerifier>,
    private val jdbc: NamedParameterJdbcTemplate
) {
    fun enabled() = properties.enabled && verifiers.ifAvailable != null

    fun verifiedUsers(ids: Collection<UUID>): Set<UUID> {
        if (ids.isEmpty() || !enabled()) return emptySet()
        return jdbc.query(
            "select user_id from phone_verifications where user_id in (:ids) and key_version = :version",
            mapOf("ids" to ids.distinct(), "version" to sharedContacts.keyVersion),
        ) { rs, _ -> rs.getObject(1, UUID::class.java) }.toSet()
    }

    fun isVerified(id: UUID) = id in verifiedUsers(listOf(id))

    fun badge(id: UUID) = properties.publicBadgeEnabled && isVerified(id)

    fun badges(ids: Collection<UUID>) = if (properties.publicBadgeEnabled) verifiedUsers(ids) else emptySet()

    fun bonusRecipients(ids: Collection<UUID>) = if (properties.activeMatchBonusMax == 1) verifiedUsers(ids) else emptySet()
}
