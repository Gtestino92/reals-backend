package com.reals.backend.config.security.authentication

import com.google.firebase.auth.FirebaseToken
import java.time.Instant

/** Claim readers for already verified Firebase ID tokens. No network access. */
internal object FirebaseTokenClaims {
    /** Firebase `auth_time` (seconds precision): when the end user last authenticated with a credential. */
    fun authTime(token: FirebaseToken): Instant? =
        (token.claims["auth_time"] as? Number)?.toLong()?.takeIf { it > 0 }?.let(Instant::ofEpochSecond)

    /**
     * True when the token's `firebase.identities` lists the phone provider. Reals primary identities are
     * password or Google only; any phone-linked identity is rejected for every request. The claim reflects
     * the account at token issuance only and says nothing about credentials linked or unlinked earlier.
     */
    fun phoneLinked(token: FirebaseToken): Boolean {
        val firebase = token.claims["firebase"] as? Map<*, *> ?: return false
        val identities = firebase["identities"] as? Map<*, *> ?: return false
        return identities.containsKey("phone")
    }
}
