package com.reals.backend.service.phone

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.SignedJWT
import com.reals.backend.config.PhoneVerificationProperties
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac

@Component
@Profile("local-firebase", "dev")
class TelegramPhoneVerifier(
    private val settings: PhoneVerificationProperties,
    private val http: TelegramProviderHttp,
    private val clock: Clock,
    mapper: ObjectMapper
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
    private var keys = emptyMap<String, RSAKey>()
    private var expires = Instant.MIN
    private var nextRefresh = Instant.MIN

    private fun binding(purpose: String, owner: UUID, attempt: UUID): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(settings.bindingKey)
        return base64(mac.doFinal("telegram|$purpose|$owner|$attempt".toByteArray()))
    }

    fun authorizationUrl(owner: UUID, attempt: UUID): String {
        val verifier = binding("pkce", owner, attempt)
        return "$ISSUER/auth?" + form("client_id" to settings.telegramClientId, "redirect_uri" to settings.telegramRedirectUri,
            "response_type" to "code", "scope" to "openid phone", "state" to binding("state", owner, attempt),
            "nonce" to binding("nonce", owner, attempt), "code_challenge_method" to "S256",
            "code_challenge" to base64(sha256(verifier)))
    }

    fun checkState(owner: UUID, attempt: UUID, state: String) {
        if (!equal(state, binding("state", owner, attempt))) throw PhoneVerificationError.proofInvalid()
    }

    fun exchange(owner: UUID, attempt: UUID, code: String): VerifiedPhonePossession {
        val basic = Base64.getEncoder().encodeToString("${settings.telegramClientId}:${settings.telegramClientSecret}".toByteArray())
        val body = form("grant_type" to "authorization_code", "code" to code, "client_id" to settings.telegramClientId,
            "redirect_uri" to settings.telegramRedirectUri, "code_verifier" to binding("pkce", owner, attempt))
        val request = HttpRequest.newBuilder(URI.create("$ISSUER/token")).header("Authorization", "Basic $basic")
            .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val response = http.send(request)
        if (response.statusCode() in listOf(400, 403)) throw PhoneVerificationError.proofInvalid()
        if (response.statusCode() != 200) throw PhoneVerificationError.providerUnavailable()
        val payload = try {
            reader.readTree(response.body())
        } catch (e: Exception) {
            logger.warn("Telegram provider invalid response stage=token_exchange reason=json_parse exceptionType={}", e.javaClass.simpleName)
            throw PhoneVerificationError.providerUnavailable()
        }
        if (payload == null || !payload.isObject) {
            logger.warn("Telegram provider invalid response stage=token_exchange reason=not_object")
            throw PhoneVerificationError.providerUnavailable()
        }
        if (payload.has("error")) throw PhoneVerificationError.proofInvalid()
        return validate(payload.string("id_token", 16384), binding("nonce", owner, attempt))
    }

    private fun validate(token: String, nonce: String): VerifiedPhonePossession = try {
        val jwt = SignedJWT.parse(token)
        if (jwt.header.algorithm != JWSAlgorithm.RS256 || !jwt.header.criticalParams.isNullOrEmpty()) invalid()
        val kid = jwt.header.keyID?.takeIf { it.length in 1..128 } ?: invalid()
        if (!jwt.verify(RSASSAVerifier(key(kid)))) invalid()
        val claims = reader.readTree(jwt.payload.toBytes())
        if (claims.string("iss", 128) != ISSUER || claims.string("aud", 64) != settings.telegramClientId ||
            !equal(claims.string("nonce", 128), nonce)) invalid()
        val subject = claims.string("sub", 255)
        val phone = claims.string("phone_number", 15)
        val verified = claims.path("phone_number_verified")
        if (!DIGITS.matches(phone) || !verified.isBoolean || !verified.asBoolean()) invalid()
        val issued = claims.timestamp("iat")
        val expiration = claims.timestamp("exp")
        val now = clock.instant()
        val latestAccepted = now.plusSeconds(30)
        if (expiration <= issued || issued > latestAccepted) invalid()
        if (claims.has("nbf") && claims.timestamp("nbf") > latestAccepted) invalid()
        if (now >= expiration || now >= issued.plus(settings.proofMaxAge)) throw PhoneVerificationError.proofStale()
        VerifiedPhonePossession(PhoneEvidenceTime.TelegramIssuance(issued, expiration), "+$phone",
            sha256("telegram-phone|$nonce"), subject)
    } catch (e: PhoneVerificationError) {
        throw e
    } catch (_: Exception) {
        invalid()
    }

    @Synchronized
    private fun key(kid: String): RSAKey {
        val now = clock.instant()
        if (now < expires) keys[kid]?.let { return it }
        if (now < nextRefresh) {
            if (now >= expires) {
                logger.warn("Telegram provider unavailable stage=jwks reason=refresh_cooldown")
                throw PhoneVerificationError.providerUnavailable()
            }
            invalid()
        }
        nextRefresh = now.plusSeconds(30)
        val response = http.send(HttpRequest.newBuilder(URI.create("$ISSUER/.well-known/jwks.json")).GET().build())
        if (response.statusCode() != 200) throw PhoneVerificationError.providerUnavailable()
        keys = try {
            val entries = reader.readTree(response.body()).path("keys")
            require(entries.isArray && entries.size() in 1..32)
            buildMap {
                for (entry in entries) {
                    if (entry.path("kty").asString() != "RSA") continue
                    val key = RSAKey.parse(entry.toString())
                    if (key.isPrivate || key.size() !in 2048..8192 ||
                        (key.algorithm != null && key.algorithm != JWSAlgorithm.RS256) ||
                        (key.keyUse != null && key.keyUse.identifier() != "sig") ||
                        (key.keyOperations != null && com.nimbusds.jose.jwk.KeyOperation.VERIFY !in key.keyOperations)) continue
                    require(put(requireNotNull(key.keyID), key) == null)
                }
            }
        } catch (e: Exception) {
            logger.warn("Telegram provider invalid response stage=jwks reason=invalid_key_set exceptionType={}", e.javaClass.simpleName)
            throw PhoneVerificationError.providerUnavailable()
        }
        expires = now.plusSeconds(300)
        return keys[kid] ?: invalid()
    }

    private fun JsonNode.timestamp(name: String): Instant {
        val value = path(name)
        if (!value.isIntegralNumber || !value.canConvertToLong() || value.asLong() !in 1..253402300799L) invalid()
        return Instant.ofEpochSecond(value.asLong())
    }

    private fun JsonNode.string(name: String, max: Int): String =
        path(name).takeIf { it.isString }?.asString()?.takeIf { it.length <= max && it.isNotBlank() } ?: invalid()

    private fun form(vararg pairs: Pair<String, String>) = pairs.joinToString("&") { (k, v) ->
        "$k=" + URLEncoder.encode(v, Charsets.UTF_8)
    }

    private fun invalid(): Nothing = throw PhoneVerificationError.proofInvalid()
    private fun equal(left: String, right: String) = MessageDigest.isEqual(left.toByteArray(), right.toByteArray())
    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    private fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private companion object {
        const val ISSUER = "https://oauth.telegram.org"
        val DIGITS = Regex("[1-9][0-9]{6,14}")
    }
}
