package com.reals.backend.config.security

import org.assertj.core.api.Assertions.assertThat
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.ResultMatcher

fun hasNoStore() = ResultMatcher { result ->
    val directives = result.response.getHeaders(HttpHeaders.CACHE_CONTROL)
        .flatMap { it.split(',') }
        .map { it.trim().lowercase() }
    assertThat(directives).contains("no-store")
}
