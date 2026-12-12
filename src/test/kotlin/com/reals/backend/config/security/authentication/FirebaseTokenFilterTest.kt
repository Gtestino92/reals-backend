package com.reals.backend.config.security.authentication

import com.github.benmanes.caffeine.cache.Ticker
import com.google.firebase.ErrorCode
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.AuthErrorCode
import com.google.firebase.auth.FirebaseToken
import com.reals.backend.config.environment.EnvironmentExposurePolicy
import com.reals.backend.config.security.SecurityRoles
import com.reals.backend.config.security.currentuser.CurrentUserAuthContext
import com.reals.backend.repository.AccountAccessState
import com.reals.backend.domain.UserAuthOrigin
import com.reals.backend.domain.UserStatus
import com.reals.backend.domain.PenaltyType
import com.reals.backend.service.EffectiveAccountBan
import com.reals.backend.service.PenaltyService
import com.reals.backend.service.UserService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FirebaseTokenFilterTest {

    private val userService = mock(UserService::class.java)
    private val penaltyService = mock(PenaltyService::class.java)
    private val firebaseTokenAuthenticationVerifier = mock(FirebaseTokenAuthenticationVerifier::class.java)
    private val localFilter = FirebaseTokenFilter(
        EnvironmentExposurePolicy.forActiveProfiles("local-firebase"),
        userService,
        penaltyService,
        firebaseTokenAuthenticationVerifier
    )
    private val prodFilter = FirebaseTokenFilter(
        EnvironmentExposurePolicy.forActiveProfiles("prod"),
        userService,
        penaltyService,
        firebaseTokenAuthenticationVerifier
    )
    private val adminFilter = FirebaseTokenFilter(
        EnvironmentExposurePolicy.forActiveProfiles("prod"),
        userService,
        penaltyService,
        firebaseTokenAuthenticationVerifier
    )

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `admin verification infrastructure failure is safe and fails closed`() {
        `when`(firebaseTokenAuthenticationVerifier.verifyAdministrative("unavailable"))
            .thenThrow(IllegalStateException("sensitive upstream detail"))
        val response = MockHttpServletResponse()
        prodFilter.doFilter(authorizedRequest("GET", "/api/admin/diagnostics/matchmaking", "unavailable"), response, MockFilterChain())
        assertEquals(503, response.status)
        assertTrue(response.contentAsString.contains("ADMIN_AUTHENTICATION_UNAVAILABLE"))
        assertFalse(response.contentAsString.contains("sensitive upstream detail"))
        assertEquals("no-store", response.getHeader("Cache-Control"))
    }

    @Test
    fun `actuator health endpoints pass without authorization header`() {
        listOf(
            "/actuator/health",
            "/actuator/health/liveness",
            "/actuator/health/readiness"
        ).forEach { path ->
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()

            localFilter.doFilter(
                MockHttpServletRequest("GET", path),
                response,
                chain
            )

            assertEquals(200, response.status)
        }
    }

    @Test
    fun `actuator info is not an authentication bypass in prod`() {
        val response = MockHttpServletResponse()

        prodFilter.doFilter(
            MockHttpServletRequest("GET", "/actuator/info"),
            response,
            MockFilterChain()
        )

        assertEquals(401, response.status)
    }

    @Test
    fun `active linked verified allowlisted firebase email receives only user authority`() {
        val authorities = adminFilter.authoritiesForActiveUser(
            user = user(firebaseUid = "firebase-admin", email = "local@example.com"),
            firebaseUid = "firebase-admin",
            firebaseEmail = " Admin@Example.com ",
            firebaseEmailVerified = true
        ).map { it.authority }.toSet()

        assertTrue(SecurityRoles.ROLE_USER in authorities)
        assertFalse(SecurityRoles.ROLE_ADMIN in authorities)
    }

    @Test
    fun `email password origin accepts password token`() {
        val decodedToken = decodedToken(
            uid = "firebase-password-origin-password",
            email = "password@example.com",
            providerValue = "password"
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-password-origin-password"), anyOffsetDateTime()))
            .thenReturn(
                user(
                    firebaseUid = "firebase-password-origin-password",
                    email = "password@example.com",
                    authOrigin = UserAuthOrigin.EMAIL_PASSWORD
                )
            )

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("GET", "/api/me", "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(200, response.status)
        assertTrue(SecurityContextHolder.getContext().authentication!!.principal is CurrentUserAuthContext)
    }

    @Test
    fun `email password origin accepts google token`() {
        val decodedToken = decodedToken(
            uid = "firebase-password-origin-google",
            email = "password-google@example.com",
            providerValue = "google.com"
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-password-origin-google"), anyOffsetDateTime()))
            .thenReturn(
                user(
                    firebaseUid = "firebase-password-origin-google",
                    email = "password-google@example.com",
                    authOrigin = UserAuthOrigin.EMAIL_PASSWORD
                )
            )

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("GET", "/api/me", "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(200, response.status)
    }

    @Test
    fun `google origin accepts google token`() {
        val decodedToken = decodedToken(
            uid = "firebase-google-origin-google",
            email = "google@example.com",
            providerValue = "google.com"
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-google-origin-google"), anyOffsetDateTime()))
            .thenReturn(
                user(
                    firebaseUid = "firebase-google-origin-google",
                    email = "google@example.com",
                    authOrigin = UserAuthOrigin.GOOGLE
                )
            )

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("GET", "/api/me", "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(200, response.status)
    }

    @Test
    fun `google origin rejects password token`() {
        val decodedToken = decodedToken(
            uid = "firebase-google-origin-password",
            email = "google-password@example.com",
            providerValue = "password"
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-google-origin-password"), anyOffsetDateTime()))
            .thenReturn(
                user(
                    firebaseUid = "firebase-google-origin-password",
                    email = "google-password@example.com",
                    authOrigin = UserAuthOrigin.GOOGLE
                )
            )

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("GET", "/api/me", "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(401, response.status)
        assertTrue(response.contentAsString.contains("AUTH_METHOD_NOT_ALLOWED"))
    }

    @Test
    fun `deleted google origin rejects password token before recovery routes`() {
        val decodedToken = decodedToken(
            uid = "firebase-deleted-google-origin-password",
            email = "deleted-google@example.com",
            providerValue = "password"
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-deleted-google-origin-password"), anyOffsetDateTime()))
            .thenReturn(
                user(
                    firebaseUid = "firebase-deleted-google-origin-password",
                    email = "deleted-google@example.com",
                    status = UserStatus.DELETED,
                    authOrigin = UserAuthOrigin.GOOGLE
                )
            )

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("POST", "/api/me/reactivation", "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(401, response.status)
        assertTrue(response.contentAsString.contains("AUTH_METHOD_NOT_ALLOWED"))
    }

    @Test
    fun `missing or unsupported firebase provider fails closed`() {
        listOf(null, "anonymous").forEach { providerValue ->
            val decodedToken = decodedToken(
                uid = "firebase-unsupported-${providerValue ?: "missing"}",
                email = "unsupported@example.com",
                providerValue = providerValue
            )
            `when`(firebaseTokenAuthenticationVerifier.verify("valid-token-${providerValue ?: "missing"}"))
                .thenReturn(decodedToken)

            val response = MockHttpServletResponse()

            localFilter.doFilter(
                authorizedRequest("POST", "/api/me/provision", "valid-token-${providerValue ?: "missing"}"),
                response,
                MockFilterChain()
            )

            assertEquals(401, response.status)
            assertTrue(response.contentAsString.contains("UNSUPPORTED_AUTH_PROVIDER"))
        }
    }

    @Test
    fun `password reset public endpoint skips bearer token authentication`() {
        val response = MockHttpServletResponse()

        localFilter.doFilter(
            MockHttpServletRequest("POST", "/api/auth/password-reset"),
            response,
            MockFilterChain()
        )

        assertEquals(200, response.status)
        Mockito.verifyNoInteractions(firebaseTokenAuthenticationVerifier)
    }

    @Test
    fun `allowed google token without grant receives only user authority`() {
        val decodedToken = decodedToken(
            uid = "firebase-admin-google",
            email = "admin@example.com",
            providerValue = "google.com"
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-admin-google"), anyOffsetDateTime()))
            .thenReturn(
                user(
                    firebaseUid = "firebase-admin-google",
                    email = "admin@example.com",
                    authOrigin = UserAuthOrigin.EMAIL_PASSWORD
                )
            )

        val response = MockHttpServletResponse()

        adminFilter.doFilter(
            authorizedRequest("GET", "/api/me", "valid-token"),
            response,
            MockFilterChain()
        )

        val authorities = SecurityContextHolder.getContext().authentication!!.authorities.map { it.authority }.toSet()
        assertEquals(200, response.status)
        assertTrue(SecurityRoles.ROLE_USER in authorities)
        assertFalse(SecurityRoles.ROLE_ADMIN in authorities)
    }

    @Test
    fun `allowlisted unverified firebase email receives user but not admin authority`() {
        val authorities = adminFilter.authoritiesForActiveUser(
            user = user(firebaseUid = "firebase-admin", email = "admin@example.com"),
            firebaseUid = "firebase-admin",
            firebaseEmail = "admin@example.com",
            firebaseEmailVerified = false
        ).map { it.authority }.toSet()

        assertTrue(SecurityRoles.ROLE_USER in authorities)
        assertFalse(SecurityRoles.ROLE_ADMIN in authorities)
    }

    @Test
    fun `allowlisted local email does not grant admin when firebase email differs`() {
        val authorities = adminFilter.authoritiesForActiveUser(
            user = user(firebaseUid = "firebase-admin", email = "admin@example.com"),
            firebaseUid = "firebase-admin",
            firebaseEmail = "different@example.com",
            firebaseEmailVerified = true
        ).map { it.authority }.toSet()

        assertTrue(SecurityRoles.ROLE_USER in authorities)
        assertFalse(SecurityRoles.ROLE_ADMIN in authorities)
    }

    @Test
    fun `deleted linked user never receives admin authority`() {
        val authorities = adminFilter.authoritiesForActiveUser(
            user = user(
                firebaseUid = "firebase-admin",
                email = "admin@example.com",
                status = UserStatus.DELETED
            ),
            firebaseUid = "firebase-admin",
            firebaseEmail = "admin@example.com",
            firebaseEmailVerified = true
        ).map { it.authority }.toSet()

        assertTrue(SecurityRoles.ROLE_USER in authorities)
        assertFalse(SecurityRoles.ROLE_ADMIN in authorities)
    }

    @Test
    fun `protected api endpoints require authorization header`() {
        val response = MockHttpServletResponse()

        localFilter.doFilter(
            MockHttpServletRequest("GET", "/api/me"),
            response,
            MockFilterChain()
        )

        assertEquals(401, response.status)
    }

    @Test
    fun `public legal document catalog passes without authorization header`() {
        val response = MockHttpServletResponse()

        localFilter.doFilter(
            MockHttpServletRequest("GET", "/api/legal/documents/current"),
            response,
            MockFilterChain()
        )

        assertEquals(200, response.status)
    }

    @Test
    fun `local-dev endpoints pass without authorization header only in local firebase profile`() {
        val localResponse = MockHttpServletResponse()
        localFilter.doFilter(
            MockHttpServletRequest("POST", "/api/local-dev/matchmaking/process"),
            localResponse,
            MockFilterChain()
        )

        val prodResponse = MockHttpServletResponse()
        prodFilter.doFilter(
            MockHttpServletRequest("POST", "/api/local-dev/matchmaking/process"),
            prodResponse,
            MockFilterChain()
        )

        assertEquals(200, localResponse.status)
        assertEquals(401, prodResponse.status)
    }

    @Test
    fun `api auth namespace is not an authentication bypass`() {
        val response = MockHttpServletResponse()

        localFilter.doFilter(
            MockHttpServletRequest("POST", "/api/auth/login"),
            response,
            MockFilterChain()
        )

        assertEquals(401, response.status)
    }

    @Test
    fun `local firebase email verification endpoint is not a local-dev authentication bypass`() {
        val response = MockHttpServletResponse()

        localFilter.doFilter(
            MockHttpServletRequest("POST", "/api/me/local-dev/email-verification"),
            response,
            MockFilterChain()
        )

        assertEquals(401, response.status)
    }

    @Test
    fun `invalid firebase token cannot call local firebase email verification endpoint`() {
        `when`(firebaseTokenAuthenticationVerifier.verify("invalid-token"))
            .thenThrow(
                FirebaseAuthException(
                    ErrorCode.UNAUTHENTICATED,
                    "invalid token",
                    null,
                    null,
                    AuthErrorCode.INVALID_ID_TOKEN
                )
            )

        val request = MockHttpServletRequest("POST", "/api/me/local-dev/email-verification")
        request.addHeader("Authorization", "Bearer invalid-token")
        val response = MockHttpServletResponse()

        localFilter.doFilter(request, response, MockFilterChain())

        assertEquals(401, response.status)
        assertTrue(response.contentAsString.contains("INVALID_TOKEN"))
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(
        "GET,/api/me/bootstrap,200",
        "GET,/api/me/bootstrap/extra,401",
        "POST,/api/me/bootstrap,401",
        "GET,/api/me/home/snapshot,401",
        "POST,/api/me/local-dev/email-verification,401"
    )
    fun `deleted accounts may only read the exact bootstrap path`(method: String, path: String, expected: Int) {
        val decodedToken = mock(FirebaseToken::class.java)

        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token"))
            .thenReturn(decodedToken)
        `when`(decodedToken.uid).thenReturn("firebase-deleted")
        `when`(decodedToken.email).thenReturn("deleted@example.com")
        `when`(decodedToken.isEmailVerified).thenReturn(true)
        `when`(decodedToken.claims).thenReturn(firebaseClaims("password"))
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-deleted"), anyOffsetDateTime()))
            .thenReturn(
                user(
                    firebaseUid = "firebase-deleted",
                    email = "deleted@example.com",
                    status = UserStatus.DELETED
                )
            )

        val request = MockHttpServletRequest(method, path)
        request.addHeader("Authorization", "Bearer valid-token")
        val response = MockHttpServletResponse()

        localFilter.doFilter(request, response, MockFilterChain())

        assertEquals(expected, response.status)
        if (expected == 401) assertTrue(response.contentAsString.contains("ACCOUNT_DELETED"))
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["/api/me", "/api/me/bootstrap", "/api/me/home/snapshot"])
    fun `effective temporary ban rejects active linked user with expiresAt`(path: String) {
        val expiresAt = OffsetDateTime.parse("2026-09-01T12:00:00Z")
        val decodedToken = decodedToken(
            uid = "firebase-temporary-ban",
            email = "temporary-ban@example.com",
            providerValue = "password"
        )
        val user = user(
            firebaseUid = "firebase-temporary-ban",
            email = "temporary-ban@example.com",
            hasEffectiveBan = true
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-temporary-ban"), anyOffsetDateTime())).thenReturn(user)
        `when`(penaltyService.resolveEffectiveBan(eqUuid(user.userId), anyOffsetDateTime())).thenReturn(
            EffectiveAccountBan(
                type = PenaltyType.TEMPORARY_BAN,
                expiresAt = expiresAt
            )
        )

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("GET", path, "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("ACCOUNT_TEMPORARILY_BANNED"))
        assertTrue(response.contentAsString.contains("\"expiresAt\":\"$expiresAt\""))
        assertEquals(null, SecurityContextHolder.getContext().authentication)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["/api/me", "/api/me/bootstrap", "/api/me/home/snapshot"])
    fun `effective permanent ban rejects active linked user without expiresAt`(path: String) {
        val decodedToken = decodedToken(
            uid = "firebase-permanent-ban",
            email = "permanent-ban@example.com",
            providerValue = "password"
        )
        val user = user(
            firebaseUid = "firebase-permanent-ban",
            email = "permanent-ban@example.com",
            hasEffectiveBan = true
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-permanent-ban"), anyOffsetDateTime())).thenReturn(user)
        `when`(penaltyService.resolveEffectiveBan(eqUuid(user.userId), anyOffsetDateTime())).thenReturn(
            EffectiveAccountBan(
                type = PenaltyType.PERMANENT_BAN,
                expiresAt = null
            )
        )

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("GET", path, "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("ACCOUNT_PERMANENTLY_BANNED"))
        assertFalse(response.contentAsString.contains("expiresAt"))
        assertEquals(null, SecurityContextHolder.getContext().authentication)
    }

    @Test
    fun `effective permanent ban allows exact appeal get with current user principal and user role only`() {
        val decodedToken = decodedToken(
            uid = "firebase-permanent-ban-appeal-get",
            email = "admin@example.com",
            providerValue = "password"
        )
        val user = user(
            firebaseUid = "firebase-permanent-ban-appeal-get",
            email = "admin@example.com",
            hasEffectiveBan = true
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-permanent-ban-appeal-get"), anyOffsetDateTime())).thenReturn(user)
        `when`(penaltyService.resolveEffectiveBan(eqUuid(user.userId), anyOffsetDateTime())).thenReturn(
            EffectiveAccountBan(
                type = PenaltyType.PERMANENT_BAN,
                expiresAt = null
            )
        )

        val response = MockHttpServletResponse()

        adminFilter.doFilter(
            authorizedRequest("GET", "/api/me/ban/appeal", "valid-token"),
            response,
            MockFilterChain()
        )

        val authentication = SecurityContextHolder.getContext().authentication!!
        val authorities = authentication.authorities.map { it.authority }.toSet()
        assertEquals(200, response.status)
        assertTrue(authentication.principal is CurrentUserAuthContext)
        assertEquals(setOf(SecurityRoles.ROLE_USER), authorities)
    }

    @Test
    fun `effective permanent ban allows exact appeal post with current user principal`() {
        val decodedToken = decodedToken(
            uid = "firebase-permanent-ban-appeal-post",
            email = "permanent-ban-post@example.com",
            providerValue = "password"
        )
        val user = user(
            firebaseUid = "firebase-permanent-ban-appeal-post",
            email = "permanent-ban-post@example.com",
            hasEffectiveBan = true
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-permanent-ban-appeal-post"), anyOffsetDateTime())).thenReturn(user)
        `when`(penaltyService.resolveEffectiveBan(eqUuid(user.userId), anyOffsetDateTime())).thenReturn(
            EffectiveAccountBan(
                type = PenaltyType.PERMANENT_BAN,
                expiresAt = null
            )
        )

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("POST", "/api/me/ban/appeal", "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(200, response.status)
        assertTrue(SecurityContextHolder.getContext().authentication!!.principal is CurrentUserAuthContext)
    }

    @Test
    fun `effective temporary ban rejects appeal endpoint`() {
        val expiresAt = OffsetDateTime.parse("2026-09-01T12:00:00Z")
        val decodedToken = decodedToken(
            uid = "firebase-temporary-ban-appeal",
            email = "temporary-ban-appeal@example.com",
            providerValue = "password"
        )
        val user = user(
            firebaseUid = "firebase-temporary-ban-appeal",
            email = "temporary-ban-appeal@example.com",
            hasEffectiveBan = true
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-temporary-ban-appeal"), anyOffsetDateTime())).thenReturn(user)
        `when`(penaltyService.resolveEffectiveBan(eqUuid(user.userId), anyOffsetDateTime())).thenReturn(
            EffectiveAccountBan(
                type = PenaltyType.TEMPORARY_BAN,
                expiresAt = expiresAt
            )
        )

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("GET", "/api/me/ban/appeal", "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("ACCOUNT_TEMPORARILY_BANNED"))
        assertEquals(null, SecurityContextHolder.getContext().authentication)
    }

    @Test
    fun `permanent ban appeal exception does not allow similar paths`() {
        val decodedToken = decodedToken(
            uid = "firebase-permanent-ban-similar-path",
            email = "permanent-ban-similar@example.com",
            providerValue = "password"
        )
        val user = user(
            firebaseUid = "firebase-permanent-ban-similar-path",
            email = "permanent-ban-similar@example.com",
            hasEffectiveBan = true
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-permanent-ban-similar-path"), anyOffsetDateTime())).thenReturn(user)
        `when`(penaltyService.resolveEffectiveBan(eqUuid(user.userId), anyOffsetDateTime())).thenReturn(
            EffectiveAccountBan(
                type = PenaltyType.PERMANENT_BAN,
                expiresAt = null
            )
        )

        listOf(
            MockHttpServletRequest("GET", "/api/me/ban/appeal/extra"),
            MockHttpServletRequest("GET", "/api/me/ban/appeals"),
            MockHttpServletRequest("PUT", "/api/me/ban/appeal")
        ).forEach { request ->
            SecurityContextHolder.clearContext()
            request.addHeader("Authorization", "Bearer valid-token")
            val response = MockHttpServletResponse()

            localFilter.doFilter(request, response, MockFilterChain())

            assertEquals(403, response.status)
            assertTrue(response.contentAsString.contains("ACCOUNT_PERMANENTLY_BANNED"))
            assertEquals(null, SecurityContextHolder.getContext().authentication)
        }
    }

    @Test
    fun `ban ending between admission and exact read allows active linked user`() {
        val decodedToken = decodedToken(
            uid = "firebase-expired-ban",
            email = "expired-ban@example.com",
            providerValue = "password"
        )
        val user = user(
            firebaseUid = "firebase-expired-ban",
            email = "expired-ban@example.com",
            hasEffectiveBan = true
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-expired-ban"), anyOffsetDateTime())).thenReturn(user)
        `when`(penaltyService.resolveEffectiveBan(eqUuid(user.userId), anyOffsetDateTime())).thenReturn(null)

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("GET", "/api/me", "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(200, response.status)
        assertTrue(SecurityContextHolder.getContext().authentication!!.principal is CurrentUserAuthContext)
    }

    @Test
    fun `active user without effective ban skips the exact ban read`() {
        val decodedToken = decodedToken(
            uid = "firebase-no-ban",
            email = "no-ban@example.com",
            providerValue = "password"
        )
        val user = user(
            firebaseUid = "firebase-no-ban",
            email = "no-ban@example.com"
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("valid-token")).thenReturn(decodedToken)
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-no-ban"), anyOffsetDateTime())).thenReturn(user)

        val response = MockHttpServletResponse()

        localFilter.doFilter(
            authorizedRequest("GET", "/api/me", "valid-token"),
            response,
            MockFilterChain()
        )

        assertEquals(200, response.status)
        assertEquals(user.userId, (SecurityContextHolder.getContext().authentication!!.principal as CurrentUserAuthContext).userId)
        Mockito.verifyNoInteractions(penaltyService)
    }

    @Test
    fun `deleted backend user remains rejected while revocation result is cached`() {
        val firebaseAuth = mock(FirebaseAuth::class.java)
        val decodedToken = mock(FirebaseToken::class.java)
        val cachedVerifier = FirebaseTokenAuthenticationVerifier(
            firebaseAuth = firebaseAuth,
            properties = FirebaseTokenAuthenticationProperties(),
            ticker = FakeTicker()
        )
        val filter = FirebaseTokenFilter(
            EnvironmentExposurePolicy.forActiveProfiles("prod"),
            userService,
            penaltyService,
            cachedVerifier
        )
        val activeUser = user(
            firebaseUid = "firebase-cached",
            email = "cached@example.com"
        )
        val deletedUser = user(
            firebaseUid = "firebase-cached",
            email = "cached@example.com",
            status = UserStatus.DELETED
        )

        `when`(firebaseAuth.verifyIdToken("cached-token", false))
            .thenReturn(decodedToken)
        `when`(firebaseAuth.verifyIdToken("cached-token", true))
            .thenReturn(decodedToken)
        `when`(decodedToken.uid).thenReturn("firebase-cached")
        `when`(decodedToken.email).thenReturn("cached@example.com")
        `when`(decodedToken.isEmailVerified).thenReturn(true)
        `when`(decodedToken.claims).thenReturn(firebaseClaims("password"))
        `when`(userService.findAccessStateByFirebaseUid(eqString("firebase-cached"), anyOffsetDateTime()))
            .thenReturn(activeUser, deletedUser)

        val firstResponse = MockHttpServletResponse()
        filter.doFilter(
            authorizedRequest("POST", "/api/chats/${UUID.randomUUID()}/messages", "cached-token"),
            firstResponse,
            MockFilterChain()
        )

        val secondResponse = MockHttpServletResponse()
        filter.doFilter(
            authorizedRequest("POST", "/api/chats/${UUID.randomUUID()}/messages", "cached-token"),
            secondResponse,
            MockFilterChain()
        )

        assertEquals(200, firstResponse.status)
        assertEquals(401, secondResponse.status)
        assertTrue(secondResponse.contentAsString.contains("ACCOUNT_DELETED"))
        Mockito.verify(firebaseAuth, Mockito.times(2)).verifyIdToken("cached-token", false)
        Mockito.verify(firebaseAuth, Mockito.times(1)).verifyIdToken("cached-token", true)
    }

    @Test
    fun `phone-authenticated tokens never authenticate ordinary, provisioning or administrative requests`() {
        val phoneToken = phoneClaimsToken(uid = "aux-phone", providerValue = "phone", identities = mapOf("phone" to listOf("+5491123456781")))
        `when`(firebaseTokenAuthenticationVerifier.verify("phone-token")).thenReturn(phoneToken)
        `when`(firebaseTokenAuthenticationVerifier.verifyAdministrative("phone-token")).thenReturn(phoneToken)
        // Even when the phone sign-in resolves to an existing Reals user's UID (phone linked to a primary identity).
        `when`(userService.findAccessStateByFirebaseUid(eqString("aux-phone"), anyOffsetDateTime()))
            .thenReturn(user(firebaseUid = "aux-phone", email = null))

        listOf(
            "GET" to "/api/me",
            "POST" to "/api/me/provision",
            "GET" to "/api/me/phone-verification",
            "POST" to "/api/me/phone-verification/attempts",
            "GET" to "/api/admin-auth/status",
            "GET" to "/api/admin/diagnostics/matchmaking"
        ).forEach { (method, path) ->
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()
            prodFilter.doFilter(authorizedRequest(method, path, "phone-token"), response, chain)
            assertEquals(401, response.status, path)
            assertTrue(response.contentAsString.contains("UNSUPPORTED_AUTH_PROVIDER"), path)
            assertEquals(null, chain.request, path)
            assertEquals(null, SecurityContextHolder.getContext().authentication, path)
        }
    }

    @Test
    fun `phone-linked identities cannot provision a Reals account`() {
        // An auxiliary phone account that later linked a password credential, then signs in by password.
        val linked = phoneClaimsToken(
            uid = "aux-linked",
            providerValue = "password",
            identities = mapOf("phone" to listOf("+5491123456781"), "email" to listOf("aux@example.com"))
        )
        `when`(firebaseTokenAuthenticationVerifier.verify("linked-token")).thenReturn(linked)
        `when`(userService.findAccessStateByFirebaseUid(eqString("aux-linked"), anyOffsetDateTime())).thenReturn(null)

        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        prodFilter.doFilter(authorizedRequest("POST", "/api/me/provision", "linked-token"), response, chain)

        assertEquals(401, response.status)
        assertTrue(response.contentAsString.contains("AUTH_METHOD_NOT_ALLOWED"))
        assertEquals(null, chain.request)
    }

    @Test
    fun `unlinked password and google tokens still provision and carry primary auth time`() {
        listOf("password", "google.com").forEach { provider ->
            val token = phoneClaimsToken(uid = "fresh-$provider", providerValue = provider, identities = mapOf("email" to listOf("x@example.com")))
            `when`(firebaseTokenAuthenticationVerifier.verify("token-$provider")).thenReturn(token)
            `when`(userService.findAccessStateByFirebaseUid(eqString("fresh-$provider"), anyOffsetDateTime())).thenReturn(null)
            val response = MockHttpServletResponse()
            prodFilter.doFilter(authorizedRequest("POST", "/api/me/provision", "token-$provider"), response, MockFilterChain())
            assertEquals(200, response.status)
            val principal = SecurityContextHolder.getContext().authentication!!.principal as FirebasePrincipal
            assertEquals("fresh-$provider", principal.uid)
            SecurityContextHolder.clearContext()
        }

        val existing = phoneClaimsToken(uid = "existing", providerValue = "password", identities = mapOf("email" to listOf("x@example.com")))
        `when`(firebaseTokenAuthenticationVerifier.verify("existing-token")).thenReturn(existing)
        `when`(userService.findAccessStateByFirebaseUid(eqString("existing"), anyOffsetDateTime()))
            .thenReturn(user(firebaseUid = "existing", email = "x@example.com"))
        prodFilter.doFilter(authorizedRequest("GET", "/api/me/phone-verification", "existing-token"), MockHttpServletResponse(), MockFilterChain())
        val context = SecurityContextHolder.getContext().authentication!!.principal as CurrentUserAuthContext
        assertEquals(java.time.Instant.ofEpochSecond(PRIMARY_AUTH_TIME), context.authTime)
    }

    @Test
    fun `existing primary users with a linked phone are rejected on every route without a database read`() {
        val adminAccessService = mock(com.reals.backend.adminauth.AdminAccessService::class.java)
        `when`(adminAccessService.eligible(Mockito.any() ?: anyIdentity())).thenReturn(true)
        val filter = FirebaseTokenFilter(
            EnvironmentExposurePolicy.forActiveProfiles("prod"), userService, penaltyService,
            firebaseTokenAuthenticationVerifier, adminAccessService
        )
        fun status(provider: String, identities: Map<String, Any>, method: String, path: String): Int {
            val token = phoneClaimsToken(uid = "primary-uid", providerValue = provider, identities = identities)
            `when`(firebaseTokenAuthenticationVerifier.verifyAdministrative("primary-token")).thenReturn(token)
            `when`(firebaseTokenAuthenticationVerifier.verify("primary-token")).thenReturn(token)
            `when`(userService.findAccessStateByFirebaseUid(eqString("primary-uid"), anyOffsetDateTime()))
                .thenReturn(user(firebaseUid = "primary-uid", email = "primary@example.com", authOrigin = UserAuthOrigin.EMAIL_PASSWORD))
            val request = authorizedRequest(method, path, "primary-token").apply {
                setAttribute(com.reals.backend.config.security.appcheck.FirebaseAppCheckFilter.VALID_APP_ID_ATTRIBUTE, "1:1:web:abc")
            }
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()
            filter.doFilter(request, response, chain)
            SecurityContextHolder.clearContext()
            if (response.status == 401) {
                assertTrue(response.contentAsString.contains("AUTH_METHOD_NOT_ALLOWED"))
                assertEquals(null, chain.request)
            }
            return response.status
        }
        val linked = mapOf("phone" to listOf("+5491123456781"))
        val routes = listOf(
            "GET" to "/api/me",
            "POST" to "/api/me/provision",
            "GET" to "/api/me/bootstrap",
            "POST" to "/api/me/reactivation",
            "GET" to "/api/me/phone-verification",
            "DELETE" to "/api/me/phone-verification",
            "GET" to "/api/admin-auth/status"
        )

        // Without a linked phone, password and Google primaries are unchanged.
        listOf(
            "password" to mapOf<String, Any>("email" to listOf("primary@example.com")),
            "google.com" to mapOf<String, Any>("google.com" to listOf("1"), "email" to listOf("primary@example.com"))
        ).forEach { (provider, identities) ->
            assertEquals(200, status(provider, identities, "GET", "/api/me"), provider)
            assertEquals(200, status(provider, identities, "GET", "/api/admin-auth/status"), provider)
        }
        Mockito.clearInvocations(userService)

        // The same primaries with a phone linked through Firebase's public APIs fail closed everywhere.
        listOf("password", "google.com").forEach { provider ->
            routes.forEach { (method, path) ->
                assertEquals(401, status(provider, linked + mapOf("email" to listOf("primary@example.com")), method, path), "$provider $path")
            }
        }
        Mockito.verify(userService, Mockito.never()).findAccessStateByFirebaseUid(Mockito.anyString(), anyOffsetDateTime())
    }

    @Test
    fun `phone link check reads only verified token claims`() {
        val token = phoneClaimsToken(uid = "claims-only", providerValue = "password", identities = mapOf("phone" to listOf("+5491123456781")))
        `when`(firebaseTokenAuthenticationVerifier.verify("claims-only-token")).thenReturn(token)
        val response = MockHttpServletResponse()
        localFilter.doFilter(authorizedRequest("GET", "/api/me", "claims-only-token"), response, MockFilterChain())
        assertEquals(401, response.status)
        // Ordinary path: only the cached verifier, never the administrative (network revocation) check.
        Mockito.verify(firebaseTokenAuthenticationVerifier).verify("claims-only-token")
        Mockito.verify(firebaseTokenAuthenticationVerifier, Mockito.never()).verifyAdministrative(Mockito.anyString())
        Mockito.verifyNoInteractions(userService, penaltyService)
    }

    private fun anyIdentity(): com.reals.backend.adminauth.AdminRequestIdentity =
        com.reals.backend.adminauth.AdminRequestIdentity(
            UUID.randomUUID(), "x", null, false, FirebaseSignInProvider.GOOGLE, 0, "app",
            com.reals.backend.adminauth.AdminGrantScope.BACKOFFICE
        )

    private fun phoneClaimsToken(uid: String, providerValue: String, identities: Map<String, Any>): FirebaseToken {
        val token = mock(FirebaseToken::class.java)
        `when`(token.uid).thenReturn(uid)
        `when`(token.email).thenReturn(null)
        `when`(token.isEmailVerified).thenReturn(false)
        `when`(token.claims).thenReturn(
            mapOf(
                "firebase" to mapOf("sign_in_provider" to providerValue, "identities" to identities),
                "auth_time" to PRIMARY_AUTH_TIME
            )
        )
        return token
    }

    @Suppress("UNUSED_PARAMETER")
    private fun user(
        firebaseUid: String,
        email: String?,
        status: UserStatus = UserStatus.ACTIVE,
        authOrigin: UserAuthOrigin? = UserAuthOrigin.EMAIL_PASSWORD,
        hasEffectiveBan: Boolean = false
    ): AccountAccessState =
        AccountAccessState(
            userId = UUID.randomUUID(),
            status = status,
            authOrigin = authOrigin,
            hasEffectiveBan = hasEffectiveBan
        )

    private fun decodedToken(
        uid: String,
        email: String?,
        emailVerified: Boolean = true,
        providerValue: String?
    ): FirebaseToken {
        val decodedToken = mock(FirebaseToken::class.java)
        `when`(decodedToken.uid).thenReturn(uid)
        `when`(decodedToken.email).thenReturn(email)
        `when`(decodedToken.isEmailVerified).thenReturn(emailVerified)
        `when`(decodedToken.claims).thenReturn(firebaseClaims(providerValue))
        return decodedToken
    }

    private fun anyOffsetDateTime(): OffsetDateTime {
        Mockito.any(OffsetDateTime::class.java)
        return OffsetDateTime.now()
    }

    private fun eqUuid(value: UUID): UUID {
        Mockito.eq(value)
        return value
    }

    private fun eqString(value: String): String {
        Mockito.eq(value)
        return value
    }

    private fun firebaseClaims(providerValue: String?): Map<String, Any> =
        if (providerValue == null) {
            mapOf("firebase" to emptyMap<String, Any>())
        } else {
            mapOf("firebase" to mapOf("sign_in_provider" to providerValue))
        }

    private fun authorizedRequest(
        method: String,
        path: String,
        token: String
    ): MockHttpServletRequest =
        MockHttpServletRequest(method, path).apply {
            addHeader("Authorization", "Bearer $token")
        }

    private companion object {
        const val PRIMARY_AUTH_TIME = 1_796_000_000L
    }

    private class FakeTicker : Ticker {
        override fun read(): Long = 0
    }
}
