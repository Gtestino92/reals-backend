package com.reals.backend.service.phone

import com.reals.backend.config.PhoneVerificationProperties
import com.reals.backend.config.security.appcheck.FirebaseAppCheckMode
import com.reals.backend.config.security.appcheck.FirebaseAppCheckProperties
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service

@Service
class PhoneProofProviders(
    private val settings: PhoneVerificationProperties,
    private val appCheck: FirebaseAppCheckProperties,
    val firebase: ObjectProvider<PhoneProofVerifier>,
    val telegram: ObjectProvider<TelegramPhoneVerifier>
) {
    fun available(): List<PhoneVerificationProvider> = buildList {
        if (settings.enabled && settings.firebaseEnabled && firebase.ifAvailable != null) add(PhoneVerificationProvider.FIREBASE)
        if (settings.enabled && settings.telegramEnabled && appCheck.mode != FirebaseAppCheckMode.DISABLED &&
            telegram.ifAvailable != null) add(PhoneVerificationProvider.TELEGRAM)
    }
}
