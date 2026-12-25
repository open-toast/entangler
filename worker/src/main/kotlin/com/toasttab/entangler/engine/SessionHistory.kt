package com.toasttab.entangler.engine

import java.util.concurrent.ConcurrentHashMap

internal class SessionHistory(
    private val idleMillis: Long,
    private val now: () -> Long
) {
    private val used = ConcurrentHashMap<String, Long>()
    private val serving = ConcurrentHashMap<String, String>()

    fun note(session: String, purpose: String, built: Boolean): String? {
        val time = now()
        val last = used.put(session, time)
        val before = serving.put(purpose, session)
        if (!built) {
            return null
        }
        return when {
            last != null && time - last >= idleMillis -> "closed idle"
            last != null -> "evicted"
            before != null && before != session -> "inputs changed"
            else -> "first use"
        }
    }
}
