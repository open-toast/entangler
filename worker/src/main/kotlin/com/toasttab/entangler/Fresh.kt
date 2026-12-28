/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.CacheLoader
import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.analyzer.api.Memo
import java.time.Duration
import java.util.concurrent.Executor

internal val FRESH: Duration = Duration.ofSeconds(1)

internal val UNUSED: Duration = Duration.ofMinutes(30)

internal class Fresh<K : Any, V>(
    interval: Duration
) : Memo<K, V> {
    private class Answer<V>(
        val value: V
    )

    private val answers = Caffeine.newBuilder().expireAfterWrite(interval).executor(Runnable::run).build<K, Answer<V>>()

    override fun get(key: K, read: (K) -> V): V =
        answers.get(key) { Answer(read(it)) }.value
}

internal class Refreshed<K : Any, V : Any>(
    interval: Duration,
    unused: Duration,
    refresher: Executor,
    now: () -> Duration,
    read: (K, V?) -> V
) {
    private val answers =
        Caffeine
            .newBuilder()
            .refreshAfterWrite(interval.coerceAtLeast(Duration.ofNanos(1)))
            .expireAfterAccess(unused)
            .executor(refresher)
            .ticker { now().toNanos() }
            .build(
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
