package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.CacheLoader
import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Duration
import java.util.concurrent.Executor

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

internal class Refreshed<K : Any, V : Any>(
    millis: Long,
    refresher: Executor,
    read: (K, V?) -> V
) {
    private val answers =
        Caffeine.newBuilder().refreshAfterWrite(Duration.ofNanos((millis * 1_000_000).coerceAtLeast(1))).executor(refresher).build(
            object : CacheLoader<K, V> {
                override fun load(key: K): V =
                    read(key, null)

                override fun reload(key: K, oldValue: V): V =
                    read(key, oldValue)
            }
        )

    fun get(key: K): V =
        answers.get(key)

    fun clear() {
        answers.invalidateAll()
    }
}
