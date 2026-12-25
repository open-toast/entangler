package com.toasttab.entangler.engine

import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap

internal class SessionHistory(
    private val idle: Duration,
    private val clock: InstantSource
) {
    private val used = ConcurrentHashMap<String, Instant>()
    private val serving = ConcurrentHashMap<String, String>()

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
