package com.reals.backend.config

import com.reals.backend.config.environment.EnvironmentExposurePolicy
import org.springframework.beans.factory.InitializingBean
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

/**
 * Startup guardrails for phone verification. Enabled verification refuses to start:
 * - in production (this implementation is DEV-only; see docs/phone-verification.md#production-activation-blockers);
 * - without the shared-contact HMAC key (`shared-contacts.enabled=true` and its secret), whose identifiers it reuses;
 * - in hosted DEV with the Firebase Auth emulator configured, which would accept unsigned tokens.
 */
@Configuration
@EnableConfigurationProperties(PhoneVerificationProperties::class)
class PhoneVerificationConfiguration(
    private val properties: PhoneVerificationProperties,
    private val sharedContacts: SharedContactsProperties,
    private val exposure: EnvironmentExposurePolicy,
    private val environment: Environment
) : InitializingBean {

    override fun afterPropertiesSet() = validate(properties, sharedContacts, exposure, environment)

    companion object {
        fun validate(
            properties: PhoneVerificationProperties,
            sharedContacts: SharedContactsProperties,
            exposure: EnvironmentExposurePolicy,
            environment: Environment
        ) {
            if (!properties.enabled) return
            check(!exposure.isProduction()) {
                "phone-verification.enabled must be false in prod until the production activation blockers are resolved"
            }
            if (properties.telegramEnabled) {
                check(properties.bindingKey != sharedContacts.key) { "Telegram requires independent attempt binding material" }
            }
            check(sharedContacts.enabled && sharedContacts.key != null) {
                "phone-verification.enabled requires shared-contacts.enabled=true with a configured shared-contacts.secret"
            }
            check(exposure.localDevEndpointsAllowed() || environment.getProperty("FIREBASE_AUTH_EMULATOR_HOST").isNullOrBlank()) {
                "phone-verification.enabled must not be combined with FIREBASE_AUTH_EMULATOR_HOST outside local profiles"
            }
        }
    }
}
