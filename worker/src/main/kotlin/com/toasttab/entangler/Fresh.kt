package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Duration

internal const val FRESH_MILLIS = 1_000L

internal class Fresh<K : Any, V>(
    millis: Long
) {
    private class Answer<V>(
        val value: V
    )

    private val answers = Caffeine.newBuilder().expireAfterWrite(Duration.ofMillis(millis)).executor(Runnable::run).build<K, Answer<V>>()

    fun get(key: K, read: (K) -> V): V =
        answers.get(key) { Answer(read(it)) }.value

    fun clear() {
        answers.invalidateAll()
    }
}
