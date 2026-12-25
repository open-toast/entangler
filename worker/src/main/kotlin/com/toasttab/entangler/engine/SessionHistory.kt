package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Duration
import java.time.Instant
import java.time.InstantSource

internal class SessionHistory(
    private val idle: Duration,
    private val clock: InstantSource
) {
    private val used = Caffeine.newBuilder().maximumSize(REMEMBERED).build<String, Instant>().asMap()
    private val serving = Caffeine.newBuilder().maximumSize(REMEMBERED).build<String, String>().asMap()

    fun note(session: String, purpose: String, built: Boolean): String? {
        val time = clock.instant()
        val last = used.put(session, time)
        val before = serving.put(purpose, session)
        if (!built) {
            return null
        }
        return when {
            last != null && Duration.between(last, time) >= idle -> "closed idle"
            last != null -> "evicted"
            before != null && before != session -> "inputs changed"
            else -> "first use"
        }
    }
}

private const val REMEMBERED = 10_000L
