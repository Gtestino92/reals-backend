package com.reals.backend.config

import com.reals.backend.config.environment.EnvironmentExposurePolicy
import com.reals.backend.config.security.ratelimit.RateLimitGroup
import com.reals.backend.config.security.ratelimit.RateLimitProperties
import com.reals.backend.config.security.ratelimit.RateLimitRuleResolver
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class PhoneVerificationConfigurationTest {

    private val keyedContacts = SharedContactsProperties(enabled = true, secret = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
    private val enabled = PhoneVerificationProperties(enabled = true)

    @Test
    fun `defaults are disabled with centralized boundaries`() {
        val defaults = PhoneVerificationProperties()
        assertEquals(true, defaults.firebaseEnabled)
        assertFalse(defaults.telegramEnabled)
        assertFalse(defaults.enabled)
        assertFalse(defaults.publicBadgeEnabled)
        assertEquals(0, defaults.activeMatchBonusMax)
        assertEquals(setOf("AR"), defaults.supportedRegions)
        assertEquals(Duration.ofMinutes(10), defaults.attemptTtl)
        assertEquals(Duration.ofMinutes(5), defaults.proofMaxAge)
        assertEquals(Duration.ofMinutes(5), defaults.recentAuthenticationMaxAge)
        // Disabled verification never constrains other configuration, including production.
        validate(defaults, SharedContactsProperties(), "prod")
    }

    @Test
    fun `production refuses to start with phone verification enabled`() {
        assertFailsWith<IllegalStateException> { validate(enabled, keyedContacts, "prod") }
    }

    @Test
    fun `enabled verification requires the shared-contact identifier key`() {
        assertFailsWith<IllegalStateException> { validate(enabled, SharedContactsProperties(), "dev") }
        validate(enabled, keyedContacts, "dev")
    }

    @Test
    fun `hosted environments refuse the Firebase Auth emulator`() {
        val emulator = MockEnvironment().withProperty("FIREBASE_AUTH_EMULATOR_HOST", "localhost:9099")
        assertFailsWith<IllegalStateException> { validate(enabled, keyedContacts, "dev", emulator) }
        validate(enabled, keyedContacts, "local-firebase", emulator)
    }

    @Test
    fun `invalid boundaries are rejected at binding time`() {
        assertFailsWith<IllegalArgumentException> { PhoneVerificationProperties(activeMatchBonusMax = -1) }
        assertFailsWith<IllegalArgumentException> { PhoneVerificationProperties(activeMatchBonusMax = 2) }
        assertFailsWith<IllegalArgumentException> { PhoneVerificationProperties(attemptTtl = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { PhoneVerificationProperties(supportedRegions = listOf("ARG")) }
        assertFailsWith<IllegalArgumentException> { PhoneVerificationProperties(recentAuthenticationMaxAge = Duration.ofHours(1)) }
    }

    @Test
    fun `phone verification writes use a dedicated per-account rate limit group`() {
        val resolver = RateLimitRuleResolver(RateLimitProperties())
        fun group(method: String, path: String) =
            resolver.resolveGroup(MockHttpServletRequest(method, path).apply { servletPath = path })
        assertEquals(RateLimitGroup.PHONE_VERIFICATION, group("POST", "/api/me/phone-verification/attempts"))
        assertEquals(RateLimitGroup.PHONE_VERIFICATION, group("POST", "/api/me/phone-verification/attempts/abc/completion"))
        assertEquals(RateLimitGroup.PHONE_VERIFICATION, group("POST", "/api/me/phone-verification/telegram/attempts"))
        assertEquals(RateLimitGroup.PHONE_VERIFICATION, group("POST", "/api/me/phone-verification/telegram/attempts/abc/completion"))
        assertEquals(RateLimitGroup.DEFAULT, group("GET", "/api/me/phone-verification"))
        assertEquals(RateLimitGroup.DEFAULT, group("DELETE", "/api/me/phone-verification"))
        val rule = resolver.resolve(MockHttpServletRequest("POST", "/api/me/phone-verification/attempts").apply {
            servletPath = "/api/me/phone-verification/attempts"
        })
        assertEquals(10, rule.capacity)
        assertEquals(600, rule.refillPeriodSeconds)
    }

    @Test
    fun telegramRequiresIndependentKeyAndExactHttpsCallback() {
        fun settings(key: String, uri: String) = PhoneVerificationProperties(
            enabled = true, telegramEnabled = true, firebaseEnabled = false, telegramClientId = "123",
            telegramClientSecret = "fixture", telegramBindingSecret = key, telegramRedirectUri = uri
        )
        val key = java.util.Base64.getEncoder().encodeToString(ByteArray(32))
        val uri = "https://example.invalid/callback"
        validate(settings(key, uri), keyedContacts, "dev")
        assertFailsWith<IllegalStateException> { validate(settings(key, uri), keyedContacts, "prod") }
        assertFailsWith<IllegalStateException> {
            validate(settings(java.util.Base64.getEncoder().encodeToString(keyedContacts.key!!.encoded), uri), keyedContacts, "dev")
        }
        assertFailsWith<IllegalArgumentException> { settings("invalid", uri) }
        assertFailsWith<IllegalArgumentException> { settings(key, "http://example.invalid/callback") }
        assertFailsWith<IllegalArgumentException> { PhoneVerificationProperties(enabled = true, telegramEnabled = true) }
    }

    @Test
    fun providerCombinationsAreOrderedAndIndependent() {
        val beans = org.springframework.beans.factory.support.DefaultListableBeanFactory()
        val firebase = com.reals.backend.service.phone.PhoneProofVerifier { throw AssertionError() }
        val telegram = org.mockito.Mockito.mock(com.reals.backend.service.phone.TelegramPhoneVerifier::class.java)
        beans.registerSingleton("firebase", firebase)
        beans.registerSingleton("telegram", telegram)
        for (f in listOf(false, true)) for (t in listOf(false, true)) {
            val settings = PhoneVerificationProperties(enabled = true, firebaseEnabled = f, telegramEnabled = t,
                telegramClientId = "123", telegramClientSecret = "fixture", telegramRedirectUri = "https://example.invalid/cb",
                telegramBindingSecret = java.util.Base64.getEncoder().encodeToString(ByteArray(32)))
            val providers = com.reals.backend.service.phone.PhoneProofProviders(settings,
                com.reals.backend.config.security.appcheck.FirebaseAppCheckProperties(com.reals.backend.config.security.appcheck.FirebaseAppCheckMode.MONITOR),
                beans.getBeanProvider(com.reals.backend.service.phone.PhoneProofVerifier::class.java),
                beans.getBeanProvider(com.reals.backend.service.phone.TelegramPhoneVerifier::class.java))
            assertEquals(listOfNotNull("FIREBASE".takeIf { f }, "TELEGRAM".takeIf { t }), providers.available().map { it.name })
        }
    }

    private fun validate(
        properties: PhoneVerificationProperties,
        contacts: SharedContactsProperties,
        profile: String,
        environment: MockEnvironment = MockEnvironment()
    ) = PhoneVerificationConfiguration.validate(properties, contacts, EnvironmentExposurePolicy.forActiveProfiles(profile), environment)
}
