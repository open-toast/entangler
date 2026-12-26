package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.CacheLoader
import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Duration
import java.util.concurrent.Executor

internal val FRESH: Duration = Duration.ofSeconds(1)

internal val UNUSED: Duration = Duration.ofMinutes(30)

internal class Fresh<K : Any, V>(
    interval: Duration
) {
    private class Answer<V>(
        val value: V
    )

    private val answers = Caffeine.newBuilder().expireAfterWrite(interval).executor(Runnable::run).build<K, Answer<V>>()

    fun get(key: K, read: (K) -> V): V =
        answers.get(key) { Answer(read(it)) }.value
}

internal class Refreshed<K : Any, V : Any>(
    interval: Duration,
    unused: Duration,
    refresher: Executor,
    read: (K, V?) -> V
) {
    private val answers =
        Caffeine.newBuilder().refreshAfterWrite(interval.coerceAtLeast(Duration.ofNanos(1))).expireAfterAccess(unused).executor(refresher).build(
            object : CacheLoader<K, V> {
                override fun load(key: K): V =
                    read(key, null)

                override fun reload(key: K, oldValue: V): V =
                    read(key, oldValue)
            }
        )

    fun get(key: K): V =
        answers.get(key)

    fun again(key: K): V {
        answers.invalidate(key)
        return answers.get(key)
    }

    fun clear() {
        answers.invalidateAll()
    }
}
