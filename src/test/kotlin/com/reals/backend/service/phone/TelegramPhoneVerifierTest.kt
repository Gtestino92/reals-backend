package com.reals.backend.service.phone

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.reals.backend.config.PhoneVerificationProperties
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TelegramPhoneVerifierTest {
    private val mapper = ObjectMapper()
    private val owner = UUID.randomUUID()
    private val attempt = UUID.randomUUID()
    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private var instant = now
    private val clock = object : Clock() {
        override fun instant() = instant
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId): Clock = Clock.fixed(instant, zone)
    }
    private val http = Mockito.mock(TelegramProviderHttp::class.java)
    private val settings = PhoneVerificationProperties(enabled = true, telegramEnabled = true, telegramClientId = "123",
        telegramClientSecret = "fixture", telegramBindingSecret = Base64.getEncoder().encodeToString(ByteArray(32)),
        telegramRedirectUri = "https://example.invalid/phone-verification/telegram/callback")
    private val verifier = TelegramPhoneVerifier(settings, http, clock, mapper)
    private val url = URI.create(verifier.authorizationUrl(owner, attempt))
    private val params = form(url.rawQuery)
    private var jwks = listOf(key)
    private var keyRequests = 0
    private var tokenStatus = 200
    private var jwksStatus = 200
    private var response = emptyMap<String, Any>()
    private var tokenRequest: HttpRequest? = null

    init {
        Mockito.doAnswer { invocation ->
            val request = invocation.getArgument<HttpRequest>(0)
            val payload = when (request.uri().toString()) {
                "https://oauth.telegram.org/.well-known/jwks.json" -> {
                    keyRequests++
                    mapOf("keys" to jwks.map { it.toPublicJWK().toJSONObject() })
                }
                "https://oauth.telegram.org/token" -> {
                    tokenRequest = request
                    response
                }
                else -> error("Unexpected provider endpoint")
            }
            @Suppress("UNCHECKED_CAST")
            val result = Mockito.mock(HttpResponse::class.java) as HttpResponse<ByteArray>
            Mockito.doReturn(if (request.uri().path == "/token") tokenStatus else jwksStatus).`when`(result).statusCode()
            Mockito.doReturn(mapper.writeValueAsBytes(payload)).`when`(result).body()
            result
        }.`when`(http).send(Mockito.any(HttpRequest::class.java) ?: HttpRequest.newBuilder(url).build())
    }

    private fun form(input: String) = input.split("&").associate {
        it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8)
    }

    private fun claims() = mutableMapOf<String, Any>(
        "iss" to "https://oauth.telegram.org", "aud" to "123", "sub" to "fixture", "nonce" to params.getValue("nonce"),
        "iat" to now.epochSecond, "exp" to now.plusSeconds(300).epochSecond, "phone_number" to "5491123456781",
        "phone_number_verified" to true
    )

    private fun signed(claims: Map<String, Any?>, signer: RSAKey = key, alg: JWSAlgorithm = JWSAlgorithm.RS256, kid: String = key.keyID): String {
        val token = JWSObject(JWSHeader.Builder(alg).keyID(kid).build(), Payload(mapper.writeValueAsString(claims)))
        token.sign(RSASSASigner(signer))
        return token.serialize()
    }

    private fun exchange(token: String): VerifiedPhonePossession {
        response = mapOf("id_token" to token)
        return verifier.exchange(owner, attempt, "fixture+code")
    }

    @Test
    fun optionalNotBeforeUsesBoundedIntegralSecondsAndInclusiveClockTolerance() {
        exchange(signed(claims()))
        val boundary = now.plusSeconds(30).epochSecond
        for (value in listOf(boundary - 1, boundary)) {
            exchange(signed(claims() + ("nbf" to value)))
        }
        for (value in listOf(boundary + 1, null, false, boundary.toString(), boundary - 0.5, 0, 253402300800L)) {
            assertEquals("PHONE_PROOF_INVALID", assertFailsWith<PhoneVerificationError> {
                exchange(signed(claims() + ("nbf" to value)))
            }.code)
        }
    }

    @Test
    fun authorizationAndExchangeAreBoundToOwnerAttemptAndPurpose() {
        assertEquals("https://oauth.telegram.org/auth", url.toString().substringBefore("?"))
        assertEquals("openid phone", params["scope"])
        assertEquals("S256", params["code_challenge_method"])
        val state = params.getValue("state")
        verifier.checkState(owner, attempt, state)
        assertFailsWith<PhoneVerificationError> { verifier.checkState(UUID.randomUUID(), attempt, state) }
        assertFailsWith<PhoneVerificationError> { verifier.checkState(owner, UUID.randomUUID(), state) }
        val evidence = exchange(signed(claims()))
        assertEquals(now, (evidence.evidence as PhoneEvidenceTime.TelegramIssuance).instant)
        assertEquals("+5491123456781", evidence.phoneNumber)
        val request = requireNotNull(tokenRequest)
        val subscriber = HttpResponse.BodySubscribers.ofByteArray()
        request.bodyPublisher().get().subscribe(object : java.util.concurrent.Flow.Subscriber<ByteBuffer> {
            override fun onSubscribe(s: java.util.concurrent.Flow.Subscription) = subscriber.onSubscribe(s)
            override fun onNext(b: ByteBuffer) = subscriber.onNext(listOf(b))
            override fun onComplete() = subscriber.onComplete()
            override fun onError(t: Throwable) = subscriber.onError(t)
        })
        val fields = form(String(subscriber.body.toCompletableFuture().join()))
        assertEquals("fixture+code", fields["code"])
        assertEquals("authorization_code", fields["grant_type"])
        assertEquals("123", fields["client_id"])
        assertEquals(settings.telegramRedirectUri, fields["redirect_uri"])
        assertEquals(settings.telegramRedirectUri, params["redirect_uri"])
        val pkce = fields.getValue("code_verifier")
        assertEquals(3, setOf(pkce, state, params.getValue("nonce")).size)
        assertEquals(params["code_challenge"], Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(pkce.toByteArray())))
        assertEquals("Basic " + Base64.getEncoder().encodeToString("123:fixture".toByteArray()),
            request.headers().firstValue("Authorization").get())
    }

    @Test
    fun rejectsInvalidSignaturesClaimsAndDenials() {
        val changes = listOf("iss" to "elsewhere", "aud" to listOf("123", "other"), "sub" to "", "nonce" to "other",
            "phone_number_verified" to "true", "phone_number_verified" to false, "phone_number" to "+5491123456781",
            "phone_number" to "123 4567", "iat" to "1", "iat" to now.plusSeconds(31).epochSecond,
            "exp" to now.epochSecond, "iat" to now.minusSeconds(300).epochSecond)
        for ((name, value) in changes) {
            assertFailsWith<PhoneVerificationError>(name) { exchange(signed(claims().apply { put(name, value) })) }
        }
        for (name in claims().keys) {
            assertFailsWith<PhoneVerificationError>(name) { exchange(signed(claims().apply { remove(name) })) }
        }
        assertFailsWith<PhoneVerificationError> { exchange(signed(claims(), other)) }
        assertFailsWith<PhoneVerificationError> { exchange(signed(claims(), alg = JWSAlgorithm.RS512)) }
        for (iat in listOf(now.minusSeconds(299), now.plusSeconds(30))) {
            assertTrue(exchange(signed(claims().apply { put("iat", iat.epochSecond) })).phoneNumber.startsWith("+"))
        }
        response = mapOf("error" to "access_denied", "id_token" to signed(claims()))
        assertEquals("PHONE_PROOF_INVALID", assertFailsWith<PhoneVerificationError> {
            verifier.exchange(owner, attempt, "fixture")
        }.code)
        assertEquals(1, keyRequests)
    }

    @Test
    fun keyRotationIsBoundedAndDropsOldKeys() {
        exchange(signed(claims()))
        jwks = listOf(other)
        val rotated = signed(claims(), other, kid = other.keyID)
        assertFailsWith<PhoneVerificationError> { exchange(rotated) }
        assertEquals(1, keyRequests)
        instant = instant.plusSeconds(30)
        exchange(rotated)
        assertFailsWith<PhoneVerificationError> { exchange(signed(claims())) }
        assertEquals(2, keyRequests)
    }

    @Test
    fun providerFailuresPreserveErrorMappingAndJwksRefreshCooldown() {
        for (status in listOf(401, 429, 500, 503)) {
            tokenStatus = status
            assertEquals("PHONE_VERIFICATION_PROVIDER_UNAVAILABLE", assertFailsWith<PhoneVerificationError> {
                exchange(signed(claims()))
            }.code)
        }
        for (status in listOf(400, 403)) {
            tokenStatus = status
            assertEquals("PHONE_PROOF_INVALID", assertFailsWith<PhoneVerificationError> {
                exchange(signed(claims()))
            }.code)
        }
        assertEquals(0, keyRequests)
        tokenStatus = 200
        jwksStatus = 503
        assertEquals("PHONE_VERIFICATION_PROVIDER_UNAVAILABLE", assertFailsWith<PhoneVerificationError> {
            exchange(signed(claims()))
        }.code)
        assertEquals(1, keyRequests)
        jwksStatus = 200
        assertEquals("PHONE_VERIFICATION_PROVIDER_UNAVAILABLE", assertFailsWith<PhoneVerificationError> {
            exchange(signed(claims()))
        }.code)
        assertEquals(1, keyRequests)
        instant = instant.plusSeconds(30)
        exchange(signed(claims()))
        assertEquals(2, keyRequests)
    }

    @Test
    fun transportDecodesGzipWithIndependentWireAndDecodedLimits() {
        fun gzip(bytes: ByteArray): ByteArray {
            val output = ByteArrayOutputStream()
            GZIPOutputStream(output).use { it.write(bytes) }
            return output.toByteArray()
        }
        val json = """{"keys":[]}""".toByteArray(Charsets.UTF_8)
        val compressed = gzip(json)
        val limit = 64 * 1024
        val exact = ByteArray(limit) { 65 }
        val oversized = ByteArray(limit + 1) { 65 }
        val corrupt = compressed.copyOf().apply {
            this[size - 8] = (this[size - 8].toInt() xor 1).toByte()
        }
        val wireLarge = gzip(ByteArray(limit).also { java.util.Random(1L).nextBytes(it) })
        assertTrue(wireLarge.size > limit)

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        fun respond(path: String, body: ByteArray, vararg encodings: String, status: Int = 200) {
            server.createContext("/$path") { exchange ->
                exchange.use {
                    encodings.forEach { encoding -> it.responseHeaders.add("Content-Encoding", encoding) }
                    it.sendResponseHeaders(status, body.size.toLong())
                    runCatching { it.responseBody.write(body) }
                }
            }
        }
        respond("plain", json)
        respond("identity", json, "identity")
        respond("gzip", compressed, "gzip")
        respond("gzip-case", compressed, "GZIP")
        respond("plain-exact", exact)
        respond("gzip-exact", gzip(exact), "gzip")
        respond("gzip-members", gzip(json) + gzip(json), "gzip")
        respond("gzip-too-large", gzip(oversized), "gzip")
        respond("gzip-members-too-large", gzip(exact) + gzip(byteArrayOf(65)), "gzip")
        respond("wire-too-large", wireLarge, "gzip")
        respond("corrupt", corrupt, "gzip")
        respond("truncated", compressed.copyOf(compressed.size - 1), "gzip")
        respond("wrong-format", json, "gzip")
        respond("unsupported", compressed, "br")
        respond("stacked", compressed, "gzip, identity")
        respond("multiple", compressed, "gzip", "identity")
        respond("provider-error", json, "br", status = 400)

        server.start()
        try {
            val transport = TelegramProviderHttp()
            fun request(path: String) = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:${server.address.port}/$path")
            ).build()
            for (path in listOf("plain", "identity", "gzip", "gzip-case")) {
                assertContentEquals(json, transport.send(request(path)).body(), path)
            }
            for (path in listOf("plain-exact", "gzip-exact")) {
                assertContentEquals(exact, transport.send(request(path)).body(), path)
            }
            assertContentEquals(json + json, transport.send(request("gzip-members")).body())
            for (path in listOf("gzip-too-large", "gzip-members-too-large", "wire-too-large", "corrupt",
                "truncated", "wrong-format", "unsupported", "stacked", "multiple")) {
                assertEquals("PHONE_VERIFICATION_PROVIDER_UNAVAILABLE", assertFailsWith<PhoneVerificationError>(path) {
                    transport.send(request(path))
                }.code, path)
            }
            // Error bodies are not parsed; preserve status-based mapping in the verifier.
            assertEquals(400, transport.send(request("provider-error")).statusCode())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun transportLimitsChunkedResponsesAndWaitTime() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/large") { exchange ->
            exchange.use {
                it.sendResponseHeaders(200, 0)
                runCatching { it.responseBody.write(ByteArray(65537)) }
            }
        }
        server.createContext("/slow") { exchange ->
            exchange.use {
                it.sendResponseHeaders(200, 0)
                release.await(15, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        server.start()
        try {
            val transport = TelegramProviderHttp()
            for (path in listOf("large", "slow")) {
                val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/$path")).build()
                assertEquals("PHONE_VERIFICATION_PROVIDER_UNAVAILABLE", assertFailsWith<PhoneVerificationError> {
                    transport.send(request)
                }.code)
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    private companion object {
        val key: RSAKey = RSAKeyGenerator(2048).keyID("fixture").generate()
        val other: RSAKey = RSAKeyGenerator(2048).keyID("next").generate()
    }
}
