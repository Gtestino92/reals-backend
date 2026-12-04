package com.reals.backend.config.security.ratelimit

import com.reals.backend.config.environment.EnvironmentExposurePolicy
import com.reals.backend.config.security.authentication.FirebasePrincipal
import com.reals.backend.config.security.currentuser.CurrentUserAuthContext
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.authority.SimpleGrantedAuthority
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

class RateLimitFilterTest {

    private val properties = RateLimitProperties(
        preAuthCapacity = 1,
        preAuthRefillTokens = 1,
        preAuthRefillPeriodSeconds = 60,
        defaultCapacity = 1,
        defaultRefillTokens = 1,
        defaultRefillPeriodSeconds = 60,
        provisionCapacity = 1,
        provisionRefillTokens = 1,
        provisionRefillPeriodSeconds = 60,
        messageCapacity = 1,
        messageRefillTokens = 1,
        messageRefillPeriodSeconds = 60,
        safetyReportCapacity = 1,
        safetyReportRefillTokens = 1,
        safetyReportRefillPeriodSeconds = 60
    )
    private val resolver = RateLimitRuleResolver(properties)
    private val exposurePolicy = EnvironmentExposurePolicy.forActiveProfiles("prod")

    @Test
    fun `replacement and additions share the authenticated import bucket`() {
        val filter = postAuthFilter()
        setPrincipal(CurrentUserAuthContext(UUID.randomUUID(), "contact-owner", null, true))
        val selection = "/api/me/shared-contacts/selection"
        repeat(properties.contactImportCapacity) {
            assertEquals(200, runPostAuth(filter, MockHttpServletRequest("PUT", selection)))
        }
        assertEquals(429, runPostAuth(filter, MockHttpServletRequest("PUT", "$selection/additions")))
    }

    @Test
    fun `audio renewal shares a dedicated per-user bucket across resources`() {
        val filter = postAuthFilter()
        fun renew(method: String = "GET") = MockHttpServletRequest(method, "/api/chats/${UUID.randomUUID()}/messages/${UUID.randomUUID()}/audio-url")
        fun signIn() = setPrincipal(CurrentUserAuthContext(UUID.randomUUID(), "fixture", null, true))
        signIn()
        repeat(19) { assertEquals(200, runPostAuth(filter, renew())) }
        assertEquals(200, runPostAuth(filter, renew("HEAD")))
        assertEquals(429, runPostAuth(filter, renew("HEAD")))
        assertEquals(429, runPostAuth(filter, renew()))
        assertEquals(200, runPostAuth(filter, MockHttpServletRequest("GET", "/api/chats/c/messages")))
        assertEquals(200, runPostAuth(filter, MockHttpServletRequest("POST", "/api/chats/c/messages")))
        signIn()
        assertEquals(200, runPostAuth(filter, renew()))
        assertEquals(RateLimitGroup.DEFAULT, resolver.resolveGroup(MockHttpServletRequest("POST", renew().requestURI)))
        assertEquals(RateLimitGroup.DEFAULT, resolver.resolveGroup(MockHttpServletRequest("GET", renew().requestURI + "/extra")))
        assertEquals("default", preAuthFilter().preAuthenticationRule(renew()).id)
    }

    @Test
    fun `renewal refill uses configured tokens and whole periods`() {
        val resolver = RateLimitRuleResolver(RateLimitProperties(audioUrlRefreshCapacity = 3,
            audioUrlRefreshRefillTokens = 2, audioUrlRefreshRefillPeriodSeconds = 7))
        val rule = resolver.resolve(MockHttpServletRequest("GET", "/api/chats/c/messages/m/audio-url"))
        val start = java.time.Instant.EPOCH
        val bucket = TokenBucket(rule.capacity, rule.refillTokens, java.time.Duration.ofSeconds(rule.refillPeriodSeconds), start)
        repeat(3) { assertTrue(bucket.tryConsume(start) is RateLimitDecision.Allowed) }
        assertTrue(bucket.tryConsume(start.plusMillis(6999)) is RateLimitDecision.Rejected)
        repeat(2) { assertTrue(bucket.tryConsume(start.plusSeconds(7)) is RateLimitDecision.Allowed) }
        assertTrue(bucket.tryConsume(start.plusSeconds(7)) is RateLimitDecision.Rejected)
    }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `admin MFA configuration defaults overrides validation and early errors`() {
        val defaults = RateLimitProperties()
        assertEquals(RateLimitRule("admin-mfa", 10, 10, 600),
            RateLimitFilter(defaults, RateLimitRuleResolver(defaults), exposurePolicy)
                .preAuthenticationRule(MockHttpServletRequest("POST", "/api/admin-auth/verify")))
        val custom = RateLimitProperties(adminMfaCapacity = 1, adminMfaRefillTokens = 2, adminMfaRefillPeriodSeconds = 120)
        val filter = RateLimitFilter(custom, RateLimitRuleResolver(custom), exposurePolicy)
        fun request() = MockHttpServletRequest("POST", "/api/admin-auth/verify")
        assertEquals(RateLimitRule("admin-mfa", 1, 2, 120), filter.preAuthenticationRule(request()))
        assertEquals(200, runPreAuth(filter, request()))
        val rejected = MockHttpServletResponse()
        filter.doFilter(request(), rejected, MockFilterChain())
        assertEquals(429, rejected.status)
        assertEquals("no-store", rejected.getHeader("Cache-Control"))
        assertTrue(rejected.getHeader("Retry-After")!!.toLong() > 0)
        assertTrue(rejected.contentAsString.contains("RATE_LIMIT_EXCEEDED"))
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { RateLimitProperties(adminMfaCapacity = 0) }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { RateLimitProperties(adminMfaRefillTokens = -1) }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { RateLimitProperties(adminMfaRefillPeriodSeconds = 0) }
    }

    @Test
    fun `post auth admin rate limit errors are no store and preserve retry after`() {
        val filter = postAuthFilter()
        setPrincipal(CurrentUserAuthContext(UUID.randomUUID(), "firebase-admin", null, true))
        fun request() = MockHttpServletRequest("POST", "/api/admin-auth/verify")
        assertEquals(200, runPostAuth(filter, request()))
        val rejected = MockHttpServletResponse()
        filter.doFilter(request(), rejected, MockFilterChain())
        assertEquals(429, rejected.status)
        assertEquals("no-store", rejected.getHeader("Cache-Control"))
        assertTrue(rejected.getHeader("Retry-After")!!.toLong() > 0)
    }

    @Test
    fun `admin MFA network limit uses remote address and ignores spoofed forwarding headers`() {
        val filter = preAuthFilter()
        fun request() = MockHttpServletRequest("POST", "/api/admin-auth/verify").apply { remoteAddr = "192.0.2.1" }
        repeat(10) { assertEquals(200, runPreAuth(filter, request())) }
        assertEquals(429, runPreAuth(filter, request().apply { addHeader("X-Forwarded-For", "192.0.2.2") }))
        assertEquals(200, runPreAuth(filter, request().apply { remoteAddr = "192.0.2.3" }))
    }

    @Test
    fun `pre auth uses same bucket for different invalid bearer values from same ip and group`() {
        val filter = preAuthFilter()

        assertEquals(200, runPreAuth(filter, provisionRequest("10.0.0.1", "invalid-token-1")))
        assertEquals(429, runPreAuth(filter, provisionRequest("10.0.0.1", "invalid-token-2")))
    }

    @Test
    fun `pre auth uses different buckets for different ips`() {
        val filter = preAuthFilter()

        assertEquals(200, runPreAuth(filter, provisionRequest("10.0.0.1", "invalid-token")))
        assertEquals(200, runPreAuth(filter, provisionRequest("10.0.0.2", "invalid-token")))
    }

    @Test
    fun `pre auth records rate limit decisions by group and outcome`() {
        val registry = SimpleMeterRegistry()
        val filter = RateLimitFilter(
            properties,
            resolver,
            exposurePolicy,
            MicrometerRateLimitMetrics(registry)
        )

        assertEquals(200, runPreAuth(filter, provisionRequest("10.0.0.1", "invalid-token-1")))
        assertEquals(429, runPreAuth(filter, provisionRequest("10.0.0.1", "invalid-token-2")))

        assertEquals(
            1.0,
            registry.get(MicrometerRateLimitMetrics.REQUESTS)
                .tag("phase", "pre_auth")
                .tag("group", "provision")
                .tag("outcome", "allowed")
                .counter()
                .count()
        )
        assertEquals(
            1.0,
            registry.get(MicrometerRateLimitMetrics.REQUESTS)
                .tag("phase", "pre_auth")
                .tag("group", "provision")
                .tag("outcome", "rejected")
                .counter()
                .count()
        )
    }

    @Test
    fun `pre auth key does not contain or hash authorization value`() {
        val filter = preAuthFilter()
        val token = "invalid-token-secret"
        val request = provisionRequest("10.0.0.1", token)
        val key = filter.rateLimitKey(request)

        assertEquals("pre-auth:provision:ip:10.0.0.1", key)
        assertFalse(key.contains(token))
        assertFalse(key.contains(sha256Prefix(token)))
    }

    @Test
    fun `password reset uses its own pre auth bucket group`() {
        val filter = preAuthFilter()
        val request = passwordResetRequest("10.0.0.1")

        assertEquals(RateLimitGroup.PASSWORD_RESET, resolver.resolveGroup(request))
        assertEquals("pre-auth:password-reset:ip:10.0.0.1", filter.rateLimitKey(request))
    }

    @Test
    fun `pre auth uses broad capacity instead of safety report capacity`() {
        val broadPreAuthProperties = RateLimitProperties(
            preAuthCapacity = 2,
            preAuthRefillTokens = 2,
            preAuthRefillPeriodSeconds = 60,
            safetyReportCapacity = 1,
            safetyReportRefillTokens = 1,
            safetyReportRefillPeriodSeconds = 86_400
        )
        val filter = RateLimitFilter(
            broadPreAuthProperties,
            RateLimitRuleResolver(broadPreAuthProperties),
            exposurePolicy
        )

        assertEquals(200, runPreAuth(filter, safetyReportRequest("10.0.0.1", "invalid-token-1")))
        assertEquals(200, runPreAuth(filter, safetyReportRequest("10.0.0.1", "invalid-token-2")))
        assertEquals(429, runPreAuth(filter, safetyReportRequest("10.0.0.1", "invalid-token-3")))
    }

    @Test
    fun `pre auth excludes actuator health`() {
        val filter = preAuthFilter()

        assertEquals(200, runPreAuth(filter, apiRequest("10.0.0.1", "token-1", "/actuator/health")))
        assertEquals(200, runPreAuth(filter, apiRequest("10.0.0.1", "token-2", "/actuator/health/readiness")))
    }

    @Test
    fun `pre auth limits actuator info using same ip bucket across bearer values`() {
        val filter = preAuthFilter()

        assertEquals(200, runPreAuth(filter, apiRequest("10.0.0.1", "invalid-token-1", "/actuator/info")))
        assertEquals(429, runPreAuth(filter, apiRequest("10.0.0.1", "invalid-token-2", "/actuator/info")))
    }

    @Test
    fun `pre auth limits actuator metrics`() {
        val filter = preAuthFilter()

        assertEquals(200, runPreAuth(filter, apiRequest("10.0.0.1", "invalid-token-1", "/actuator/metrics")))
        assertEquals(429, runPreAuth(filter, apiRequest("10.0.0.1", "invalid-token-2", "/actuator/metrics/jvm.memory.used")))
    }

    @Test
    fun `post auth uses backend user id for provisioned principals across token rotations`() {
        val filter = postAuthFilter()
        val userId = UUID.randomUUID()
        setPrincipal(
            CurrentUserAuthContext(
                userId = userId,
                firebaseUid = "firebase-user",
                email = "user@example.com",
                emailVerified = false
            )
        )

        assertEquals(200, runPostAuth(filter, apiRequest("10.0.0.1", "token-1", "/api/me")))
        assertEquals(429, runPostAuth(filter, apiRequest("10.0.0.1", "token-2", "/api/me")))
        assertEquals("post-auth:default:user:$userId", filter.rateLimitKey(resolver.resolve(apiRequest()), filter.principalIdentity()!!))
    }

    @Test
    fun `post auth records rate limit decisions by group and outcome`() {
        val registry = SimpleMeterRegistry()
        val filter = PostAuthenticationRateLimitFilter(
            properties,
            resolver,
            exposurePolicy,
            MicrometerRateLimitMetrics(registry)
        )
        setPrincipal(CurrentUserAuthContext(UUID.randomUUID(), "firebase-user", null, false))

        assertEquals(200, runPostAuth(filter, safetyReportRequest("10.0.0.1", "token-1")))
        assertEquals(429, runPostAuth(filter, safetyReportRequest("10.0.0.1", "token-2")))

        assertEquals(
            1.0,
            registry.get(MicrometerRateLimitMetrics.REQUESTS)
                .tag("phase", "post_auth")
                .tag("group", "safety-reports")
                .tag("outcome", "allowed")
                .counter()
                .count()
        )
        assertEquals(
            1.0,
            registry.get(MicrometerRateLimitMetrics.REQUESTS)
                .tag("phase", "post_auth")
                .tag("group", "safety-reports")
                .tag("outcome", "rejected")
                .counter()
                .count()
        )
    }

    @Test
    fun `post auth uses firebase uid for unprovisioned principals`() {
        val filter = postAuthFilter()
        setPrincipal(FirebasePrincipal(uid = "firebase-unprovisioned", email = "user@example.com", emailVerified = true))

        val identity = filter.principalIdentity()

        assertEquals(PrincipalRateLimitIdentity("firebase", "firebase-unprovisioned"), identity)
    }

    @Test
    fun `post auth gives different users different buckets`() {
        val filter = postAuthFilter()

        setPrincipal(CurrentUserAuthContext(UUID.randomUUID(), "firebase-a", null, false))
        assertEquals(200, runPostAuth(filter, apiRequest("10.0.0.1", "token-a", "/api/me")))

        setPrincipal(CurrentUserAuthContext(UUID.randomUUID(), "firebase-b", null, false))
        assertEquals(200, runPostAuth(filter, apiRequest("10.0.0.1", "token-b", "/api/me")))
    }

    @Test
    fun `post auth safety report quota is user specific behind same ip`() {
        val filter = postAuthFilter()
        val userA = UUID.randomUUID()
        val userB = UUID.randomUUID()

        setPrincipal(CurrentUserAuthContext(userA, "firebase-a", null, false))
        assertEquals(200, runPostAuth(filter, safetyReportRequest("10.0.0.1", "token-a-1")))
        assertEquals(429, runPostAuth(filter, safetyReportRequest("10.0.0.1", "token-a-2")))

        setPrincipal(CurrentUserAuthContext(userB, "firebase-b", null, false))
        assertEquals(200, runPostAuth(filter, safetyReportRequest("10.0.0.1", "token-b-1")))
    }

    @Test
    fun `post auth keeps endpoint groups distinct`() {
        val filter = postAuthFilter()
        setPrincipal(CurrentUserAuthContext(UUID.randomUUID(), "firebase-user", null, false))

        assertEquals(200, runPostAuth(filter, apiRequest("10.0.0.1", "token", "/api/me")))
        assertEquals(
            200,
            runPostAuth(
                filter,
                apiRequest("10.0.0.1", "token", "/api/chats/${UUID.randomUUID()}/messages").apply {
                    method = "POST"
                }
            )
        )
    }

    @Test
    fun `post auth upload and replacement share profile photo upload bucket`() {
        val properties = RateLimitProperties(
            profilePhotoCapacity = 1,
            profilePhotoRefillTokens = 1,
            profilePhotoRefillPeriodSeconds = 60
        )
        val filter = PostAuthenticationRateLimitFilter(
            properties,
            RateLimitRuleResolver(properties),
            exposurePolicy
        )
        setPrincipal(CurrentUserAuthContext(UUID.randomUUID(), "firebase-user", null, true))

        assertEquals(200, runPostAuth(filter, profilePhotoUploadRequest()))
        assertEquals(429, runPostAuth(filter, profilePhotoReplacementRequest()))
    }

    @Test
    fun `post auth token refresh for same backend user does not reset upload bucket`() {
        val properties = RateLimitProperties(
            profilePhotoCapacity = 1,
            profilePhotoRefillTokens = 1,
            profilePhotoRefillPeriodSeconds = 60
        )
        val resolver = RateLimitRuleResolver(properties)
        val filter = PostAuthenticationRateLimitFilter(properties, resolver, exposurePolicy)
        val userId = UUID.randomUUID()

        setPrincipal(CurrentUserAuthContext(userId, "firebase-old-token", null, true))
        assertEquals(200, runPostAuth(filter, profilePhotoUploadRequest(bearerToken = "token-1")))

        setPrincipal(CurrentUserAuthContext(userId, "firebase-new-token", null, true))
        assertEquals(429, runPostAuth(filter, profilePhotoReplacementRequest(bearerToken = "token-2")))
        assertEquals(
            "post-auth:profile-photo-uploads:user:$userId",
            filter.rateLimitKey(resolver.resolve(profilePhotoUploadRequest()), filter.principalIdentity()!!)
        )
    }

    @Test
    fun `post auth delete and reorder do not consume profile photo upload bucket`() {
        val properties = RateLimitProperties(
            profilePhotoCapacity = 1,
            profilePhotoRefillTokens = 1,
            profilePhotoRefillPeriodSeconds = 60,
            defaultCapacity = 10,
            defaultRefillTokens = 10
        )
        val filter = PostAuthenticationRateLimitFilter(
            properties,
            RateLimitRuleResolver(properties),
            exposurePolicy
        )
        setPrincipal(CurrentUserAuthContext(UUID.randomUUID(), "firebase-user", null, true))

        assertEquals(200, runPostAuth(filter, profilePhotoDeleteRequest()))
        assertEquals(200, runPostAuth(filter, profilePhotoReorderRequest()))
        assertEquals(200, runPostAuth(filter, profilePhotoUploadRequest()))
        assertEquals(429, runPostAuth(filter, profilePhotoReplacementRequest()))
    }

    @Test
    fun `post auth supports local dev string principal`() {
        val filter = postAuthFilter()
        setPrincipal("00000000-0000-0000-0000-000000000001")

        assertEquals(
            PrincipalRateLimitIdentity("local-dev", "00000000-0000-0000-0000-000000000001"),
            filter.principalIdentity()
        )
    }

    @Test
    fun `dedicated reset policy limits anonymous requests and ignores spoofed forwarding headers`() {
        val configured = RateLimitProperties(passwordResetEnabled = true)
        val filter = RateLimitFilter(configured, RateLimitRuleResolver(configured), exposurePolicy)
        assertEquals(null, SecurityContextHolder.getContext().authentication)
        repeat(10) { assertEquals(200, runPreAuth(filter, passwordResetRequest("10.0.0.1"))) }
        val rejected = MockHttpServletResponse()
        filter.doFilter(passwordResetRequest("10.0.0.1").apply {
            addHeader("X-Forwarded-For", "203.0.113.10")
            addHeader("Forwarded", "for=203.0.113.11")
            addHeader("X-Real-IP", "203.0.113.12")
        }, rejected, MockFilterChain())
        assertEquals(429, rejected.status)
        assertTrue(rejected.getHeader("Retry-After")!!.toLong() in 1..3600)
        assertEquals("application/json", rejected.contentType?.substringBefore(';'))
        assertTrue(rejected.contentAsString.contains("\"code\":\"RATE_LIMIT_EXCEEDED\""))
        assertEquals(200, runPreAuth(filter, passwordResetRequest("10.0.0.2")))
        assertEquals(600, filter.preAuthenticationRule(provisionRequest("10.0.0.1", "invalid")).capacity)
        assertEquals(600, filter.preAuthenticationRule(passwordResetRequest("10.0.0.1").apply { method = "GET" }).capacity)
        assertEquals(600, filter.preAuthenticationRule(passwordResetRequest("10.0.0.1").apply {
            requestURI = "/api/auth/password-reset/other"
        }).capacity)
    }

    @Test
    fun `trusted ingress separates password reset buckets by resolved client`() {
        val configured = RateLimitProperties(passwordResetEnabled = true)
        val filter = RateLimitFilter(
            configured, RateLimitRuleResolver(configured), exposurePolicy,
            clientIpResolver = com.reals.backend.config.security.ClientIpResolver("10.0.0.1")
        )
        fun reset(client: String) = passwordResetRequest("10.0.0.1").apply {
            addHeader("X-Real-IP", client)
            addHeader("X-Forwarded-For", "203.0.113.100")
        }
        repeat(10) { assertEquals(200, runPreAuth(filter, reset("192.0.2.1"))) }
        assertEquals(429, runPreAuth(filter, reset("192.0.2.1")))
        assertEquals(200, runPreAuth(filter, reset("192.0.2.2")))
    }

    @Test
    fun `dedicated reset is opt in and local exemptions and disabled limiter are preserved`() {
        assertFalse(RateLimitProperties().passwordResetEnabled)
        assertEquals(properties.preAuthCapacity, preAuthFilter().preAuthenticationRule(passwordResetRequest("10.0.0.1")).capacity)
        for (profile in listOf("local-firebase", "local-nodb")) {
            val filter = RateLimitFilter(properties, resolver, EnvironmentExposurePolicy.forActiveProfiles(profile))
            repeat(2) { assertEquals(200, runPreAuth(filter, apiRequest(path = "/api/local-dev/test"))) }
        }
        val disabled = properties.copy(enabled = false, passwordResetEnabled = true)
        val filter = RateLimitFilter(disabled, RateLimitRuleResolver(disabled), exposurePolicy)
        repeat(11) { assertEquals(200, runPreAuth(filter, passwordResetRequest("10.0.0.1"))) }
    }

    private fun preAuthFilter(): RateLimitFilter =
        RateLimitFilter(properties, resolver, exposurePolicy)

    private fun postAuthFilter(): PostAuthenticationRateLimitFilter =
        PostAuthenticationRateLimitFilter(properties, resolver, exposurePolicy)

    private fun runPreAuth(filter: RateLimitFilter, request: MockHttpServletRequest): Int {
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        return response.status
    }

    private fun runPostAuth(filter: PostAuthenticationRateLimitFilter, request: MockHttpServletRequest): Int {
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        return response.status
    }

    private fun provisionRequest(remoteAddr: String, bearerToken: String): MockHttpServletRequest =
        apiRequest(remoteAddr, bearerToken, "/api/me/provision").apply {
            method = "POST"
        }

    private fun safetyReportRequest(remoteAddr: String, bearerToken: String): MockHttpServletRequest =
        apiRequest(remoteAddr, bearerToken, "/api/safety/reports").apply {
            method = "POST"
        }

    private fun passwordResetRequest(remoteAddr: String): MockHttpServletRequest =
        MockHttpServletRequest("POST", "/api/auth/password-reset").apply {
            setRemoteAddr(remoteAddr)
        }

    private fun profilePhotoUploadRequest(
        remoteAddr: String = "10.0.0.1",
        bearerToken: String = "token"
    ): MockHttpServletRequest =
        apiRequest(remoteAddr, bearerToken, "/api/me/profile/photos").apply {
            method = "POST"
        }

    private fun profilePhotoReplacementRequest(
        remoteAddr: String = "10.0.0.1",
        bearerToken: String = "token"
    ): MockHttpServletRequest =
        apiRequest(remoteAddr, bearerToken, "/api/me/profile/photos/${UUID.randomUUID()}/file").apply {
            method = "PUT"
        }

    private fun profilePhotoDeleteRequest(): MockHttpServletRequest =
        apiRequest(path = "/api/me/profile/photos/${UUID.randomUUID()}").apply {
            method = "DELETE"
        }

    private fun profilePhotoReorderRequest(): MockHttpServletRequest =
        apiRequest(path = "/api/me/profile/photos/reorder").apply {
            method = "PUT"
        }

    private fun apiRequest(
        remoteAddr: String = "10.0.0.1",
        bearerToken: String = "token",
        path: String = "/api/me"
    ): MockHttpServletRequest =
        MockHttpServletRequest("GET", path).apply {
            setRemoteAddr(remoteAddr)
            addHeader("Authorization", "Bearer $bearerToken")
        }

    private fun setPrincipal(principal: Any) {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(
                principal,
                null,
                listOf(SimpleGrantedAuthority("ROLE_USER"))
            )
    }

    private fun sha256Prefix(value: String): String =
        HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
        ).take(32)
}
