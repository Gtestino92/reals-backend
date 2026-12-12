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

    fun supported(number: NormalizedPhoneNumber): Boolean = number.regionCode in properties.supportedRegions

    fun digest(number: NormalizedPhoneNumber): ByteArray = pseudonymizer.identifier(number.e164)

    private companion object {
        const val MAX_INPUT_LENGTH = 32
    }
}
