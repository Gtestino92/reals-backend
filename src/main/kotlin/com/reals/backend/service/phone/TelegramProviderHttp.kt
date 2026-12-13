package com.reals.backend.service.phone

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

@Component
@Profile("dev", "local-firebase")
class TelegramProviderHttp {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val client by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build()
    }

    fun send(request: HttpRequest): HttpResponse<ByteArray> {
        // Never log the URI, headers, body, exception message or throwable.
        val stage = when (request.uri().path) {
            "/token" -> "token_exchange"
            "/.well-known/jwks.json" -> "jwks"
            else -> "other"
        }
        val started = System.nanoTime()
        val pending = client.sendAsync(request) { info ->
            // Decode within the body subscriber so the existing wait deadline covers decoding too.
            // Non-200 bodies are never interpreted; retain their status mapping and wire-size limit.
            if (info.statusCode() == 200) {
                HttpResponse.BodySubscribers.mapping(boundedBody()) { bytes ->
                    decodeBody(bytes, info.headers().allValues("Content-Encoding"))
                }
            } else boundedBody()
        }
        return try {
            val response = pending.get(5, TimeUnit.SECONDS)
            logger.info("Telegram provider response stage={} status={} durationMs={}",
                stage, response.statusCode(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            response
        } catch (e: Exception) {
            pending.cancel(true)
            if (e is InterruptedException) Thread.currentThread().interrupt()
            val cause = if (e is ExecutionException) e.cause ?: e else e
            logger.warn("Telegram provider transport failure stage={} exceptionType={} durationMs={}",
                stage, cause.javaClass.simpleName, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            throw PhoneVerificationError.providerUnavailable()
        }
    }

    private fun decodeBody(bytes: ByteArray, encodings: List<String>): ByteArray {
        if (encodings.isEmpty()) return bytes
        val encoding = encodings.singleOrNull()?.trim()
        if (encoding.equals("identity", ignoreCase = true)) return bytes
        if (!encoding.equals("gzip", ignoreCase = true)) throw IOException("Unsupported provider encoding")

        // The input was already bounded by boundedBody. Read at most one byte beyond
        // the decoded limit, including across concatenated gzip members.
        return GZIPInputStream(ByteArrayInputStream(bytes)).use { gzip ->
            val decoded = gzip.readNBytes(MAX_BODY_BYTES + 1)
            if (decoded.size > MAX_BODY_BYTES) throw IOException("Oversized decoded provider response")
            decoded
        }
    }

    private fun boundedBody(): HttpResponse.BodySubscriber<ByteArray> {
        val delegate = HttpResponse.BodySubscribers.ofByteArray()
        return object : HttpResponse.BodySubscriber<ByteArray> by delegate {
            private lateinit var subscription: Flow.Subscription
            private var bytes = 0L

            override fun onSubscribe(value: Flow.Subscription) {
                subscription = value
                delegate.onSubscribe(value)
            }

            override fun onNext(items: List<ByteBuffer>) {
                bytes += items.sumOf { it.remaining().toLong() }
                if (bytes > MAX_BODY_BYTES) {
                    subscription.cancel()
                    delegate.onError(IOException("Oversized provider response"))
                } else delegate.onNext(items)
            }
        }
    }

    private companion object {
        const val MAX_BODY_BYTES = 64 * 1024
    }
}
