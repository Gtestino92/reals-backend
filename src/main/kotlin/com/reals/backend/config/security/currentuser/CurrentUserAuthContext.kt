package com.reals.backend.config.security.currentuser

import com.reals.backend.config.security.authentication.FirebaseSignInProvider
import java.time.Instant
import java.util.UUID

data class CurrentUserAuthContext(
    val userId: UUID,
    val firebaseUid: String?,
    val email: String?,
    val emailVerified: Boolean,
    val signInProvider: FirebaseSignInProvider? = null,
    /** Primary Firebase `auth_time`; null when the principal did not come from a Firebase ID token. */
    val authTime: Instant? = null
)
