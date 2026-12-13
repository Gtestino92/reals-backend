package com.reals.backend.service.phone

import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.reals.backend.config.PhoneVerificationProperties
import com.reals.backend.service.contacts.ContactPhoneNormalizer
import com.reals.backend.service.contacts.ContactPseudonymizer
import org.springframework.stereotype.Component

class NormalizedPhoneNumber(val e164: String, val regionCode: String) {
    val lastDigits: String get() = e164.takeLast(2)
    override fun toString(): String = "NormalizedPhoneNumber(regionCode=$regionCode)"
}

/**
 * Normalization and pseudonymization of verified numbers. Reuses the shared-contact libphonenumber
 * normalization and HMAC identifier so a verified number can later be compared with imported contacts.
 */
@Component
class PhoneNumberPolicy(
    private val properties: PhoneVerificationProperties,
    private val normalizer: ContactPhoneNormalizer,
    private val pseudonymizer: ContactPseudonymizer
) {
    private val phones = PhoneNumberUtil.getInstance()

    /** Requires international form (leading '+'); national dial strings are rejected rather than guessed. */
    fun normalize(input: String): NormalizedPhoneNumber? {
        val value = input.trim()
        if (value.length > MAX_INPUT_LENGTH || !value.startsWith("+")) return null
        val e164 = normalizer.normalize(value, null) ?: return null
        val region = phones.getRegionCodeForNumber(phones.parse(e164, "ZZ")) ?: return null
        return NormalizedPhoneNumber(e164, region)
    }

    /** Only signed Telegram account numbers supply the known-mobile context for Argentina. */
    fun verifiedTelegramNumber(input: String): NormalizedPhoneNumber? {
        val number = normalize(input) ?: return null
        if (number.e164 != input) return null
        if (number.regionCode != "AR") return number
        fun isMobile(value: NormalizedPhoneNumber) =
            phones.getNumberType(phones.parse(value.e164, "AR")) == PhoneNumberUtil.PhoneNumberType.MOBILE
        if (isMobile(number)) return number
        val candidate = "+549" + input.removePrefix("+54")
        return normalize(candidate)?.takeIf { it.e164 == candidate && it.regionCode == "AR" && isMobile(it) }
    }

    fun supported(number: NormalizedPhoneNumber, provider: PhoneVerificationProvider): Boolean = when (provider) {
        PhoneVerificationProvider.FIREBASE -> number.regionCode in properties.supportedRegions
        PhoneVerificationProvider.TELEGRAM -> number.regionCode in phones.supportedRegions
    }

    /** Previous Telegram versions could persist the valid AR spelling without the mobile 9. */
    fun legacyTelegramDigest(number: NormalizedPhoneNumber): ByteArray? {
        if (number.regionCode != "AR" || !number.e164.startsWith("+549")) return null
        val previous = "+54" + number.e164.removePrefix("+549")
        if (verifiedTelegramNumber(previous)?.e164 != number.e164) return null
        return pseudonymizer.identifier(previous)
    }

    fun digest(number: NormalizedPhoneNumber): ByteArray = pseudonymizer.identifier(number.e164)

    private companion object {
        const val MAX_INPUT_LENGTH = 32
    }
}
