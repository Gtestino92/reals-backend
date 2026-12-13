package com.reals.backend.service.phone

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit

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
        val pending = client.sendAsync(request) { boundedBody() }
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
                if (bytes > 64 * 1024) {
                    subscription.cancel()
                    delegate.onError(IOException("Oversized provider response"))
                } else delegate.onNext(items)
            }
        }
    }
}
