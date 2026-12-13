package com.reals.backend.service.phone

import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit

@Component
@Profile("dev", "local-firebase")
class TelegramProviderHttp {
    private val client by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build()
    }

    fun send(request: HttpRequest): HttpResponse<ByteArray> {
        val pending = client.sendAsync(request) { boundedBody() }
        return try {
            pending.get(5, TimeUnit.SECONDS)
        } catch (e: Exception) {
            pending.cancel(true)
            if (e is InterruptedException) Thread.currentThread().interrupt()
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
