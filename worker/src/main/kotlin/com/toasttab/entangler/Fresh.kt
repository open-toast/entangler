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
import com.github.benmanes.caffeine.cache.RemovalCause
import com.github.benmanes.caffeine.cache.Scheduler
import com.toasttab.entangler.analyzer.api.Memo
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

internal val FRESH: Duration = Duration.ofSeconds(1)

internal val UNUSED: Duration = Duration.ofMinutes(30)

internal const val SOURCES = "sources"

internal class Spans {
    private val bound = ThreadLocal<Span?>()

    fun open(): Span =
        Span(bound)

    fun current(): Span? =
        bound.get()?.takeIf { it.open }
}

internal class Span(
    private val bound: ThreadLocal<Span?>
) : AutoCloseable {
    private val releases = ConcurrentLinkedQueue<() -> Unit>()
    private val counts = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile
    var open = true
        private set

    fun onClose(release: () -> Unit) {
        releases += release
        if (!open) {
            close()
        }
    }

    fun count(what: String) {
        counts.computeIfAbsent(what) { AtomicInteger() }.incrementAndGet()
    }

    fun counted(what: String): Int =
        counts[what]?.get() ?: 0

    fun <T> during(block: () -> T): T {
        val before = bound.get()
        bound.set(this)
        try {
            return block()
        } finally {
            bound.set(before)
        }
    }

    override fun close() {
        open = false
        while (true) {
            val release = releases.poll() ?: return
            release()
        }
    }
}

private class Reads<K : Any, V> {
    class Read<V> {
        private val done = CompletableFuture<Result<V>>()

        @Volatile
        var changed = false

        val value: V
            get() = done.join().getOrThrow()

        fun run(read: () -> V): Read<V> {
            done.complete(runCatching(read))
            return this
        }
    }

    private val under = ConcurrentHashMap<K, Read<V>>()

    fun of(key: K, known: () -> Read<V>?, read: () -> V, keep: (Read<V>) -> Unit): Read<V> {
        val mine = Read<V>()
        var kept: Read<V>? = null
        val begun =
            under.compute(key) { _, last ->
                if (last != null && !last.changed) {
                    last
                } else {
                    kept = known()
                    if (kept == null) mine else last
                }
            }
        val answer = kept ?: begun ?: mine
        if (answer !== mine) {
            answer.value
            return answer
        }
        try {
            mine.run(read).value
            keep(mine)
        } finally {
            under.remove(key, mine)
        }
        return mine
    }

    fun changed(key: K) {
        under[key]?.changed = true
    }

    fun changed() {
        under.values.forEach { it.changed = true }
    }
}

internal class Fresh<K : Any, V>(
    private val spans: Spans,
    interval: Duration,
) : Memo<K, V> {
    private val answers = Caffeine.newBuilder().expireAfterWrite(interval).executor(Runnable::run).build<K, Reads.Read<V>>()
    private val held = ConcurrentHashMap<Span, ConcurrentHashMap<K, Reads.Read<V>>>()
    private val reads = Reads<K, V>()

    override fun get(key: K, read: (K) -> V): V {
        val span = spans.current() ?: return answer(key, read).value
        return within(span, key, read)
    }

    fun within(span: Span, key: K, read: (K) -> V): V {
        var added = false
        val kept =
            held.computeIfAbsent(span) {
                added = true
                ConcurrentHashMap()
            }
        if (added) {
            span.onClose { held.remove(span) }
        }
        val mine = Reads.Read<V>()
        kept.putIfAbsent(key, mine)?.let { return it.value }
        try {
            return mine.run { answer(key, read).value }.value
        } catch (failure: Throwable) {
            kept.remove(key, mine)
            throw failure
        }
    }

    private fun answer(key: K, read: (K) -> V): Reads.Read<V> {
        val known = { answers.getIfPresent(key)?.takeIf { !it.changed } }
        return known() ?: reads.of(key, known, { read(key) }) { keep(key, it) }
    }

    private fun keep(key: K, answer: Reads.Read<V>) {
        answers.asMap().compute(key) { _, last -> if (answer.changed) last else answer }
    }

    fun forget(key: K) {
        reads.changed(key)
        answers.getIfPresent(key)?.changed = true
        answers.invalidate(key)
        held.values.forEach { it.remove(key) }
    }

    fun clear() {
        reads.changed()
        answers.asMap().values.forEach { it.changed = true }
        answers.invalidateAll()
        held.values.forEach { it.clear() }
    }
}

internal class Kept<K : Any, V : Any>(
    unused: Duration,
    now: () -> Duration,
    expiry: Scheduler,
    private val read: (K, V?) -> V,
    dropped: (K) -> Unit
) {
    private class Answer<V>(
        val value: V,
        val changes: AtomicInteger,
        val read: Int
    ) {
        val stale: Boolean
            get() = changes.get() != read
    }

    private val answers =
        Caffeine
            .newBuilder()
            .expireAfterAccess(unused)
            .ticker { now().toNanos() }
            .scheduler(expiry)
            .executor(Runnable::run)
            .removalListener<K, Answer<V>> { key, _, cause ->
                if (key != null && cause != RemovalCause.REPLACED) {
                    dropped(key)
                }
            }
            .build<K, Answer<V>>()

    private val reading = ConcurrentHashMap<K, CompletableFuture<Answer<V>>>()

    fun get(key: K): V {
        answers.getIfPresent(key)?.takeIf { !it.stale }?.let { return it.value }
        val mine = CompletableFuture<Answer<V>>()
        val under = reading.putIfAbsent(key, mine)
        if (under != null) {
            return awaited(under).value
        }
        try {
            val last = answers.getIfPresent(key)
            val answer = if (last != null && !last.stale) last else again(key, last).also { answers.put(key, it) }
            mine.complete(answer)
            return answer.value
        } catch (failure: Throwable) {
            mine.completeExceptionally(failure)
            throw failure
        } finally {
            reading.remove(key, mine)
        }
    }

    fun known(key: K): V? =
        answers.getIfPresent(key)?.takeIf { !it.stale }?.value

    private fun awaited(read: CompletableFuture<Answer<V>>): Answer<V> =
        try {
            read.join()
        } catch (failure: CompletionException) {
            throw failure.cause ?: failure
        }

    fun changed(key: K) {
        answers.policy().getIfPresentQuietly(key)?.changes?.incrementAndGet()
    }

    fun changed() {
        answers.asMap().values.forEach { it.changes.incrementAndGet() }
    }

    private fun again(key: K, last: Answer<V>?): Answer<V> {
        val changes = last?.changes ?: AtomicInteger()
        val before = changes.get()
        return Answer(read(key, last?.value), changes, before)
    }
}

internal class Refreshed<K : Any, V : Any>(
    interval: Duration,
    unused: Duration,
    refresher: Executor,
    now: () -> Duration,
    private val read: (K, V?) -> V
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
    private val reads = Reads<K, V>()

    fun get(key: K): V =
        answers.getIfPresent(key) ?: first(key, null)

    private fun first(key: K, last: V?): V {
        val known = { answers.policy().getIfPresentQuietly(key)?.let { kept -> Reads.Read<V>().run { kept } } }
        return reads.of(key, known, { read(key, last) }) { keep(key, it) }.value
    }

    private fun keep(key: K, first: Reads.Read<V>) {
        answers.asMap().compute(key) { _, last -> if (first.changed) last else first.value }
    }

    fun kept(key: K): V? =
        answers.policy().getIfPresentQuietly(key)

    /**
     * A read already in progress for [key] can predate the change that made its result stale. Only cached values are checked
     * against [stale].
     */
    fun renewed(key: K, stale: (V) -> Boolean): V {
        val known = { answers.policy().getIfPresentQuietly(key)?.takeIf { !stale(it) }?.let { kept -> Reads.Read<V>().run { kept } } }
        return reads.of(key, known, { read(key, null) }) { keep(key, it) }.value
    }

    fun again(key: K): V {
        reads.changed(key)
        answers.invalidate(key)
        return get(key)
    }

    fun again(key: K, last: V): V {
        reads.changed(key)
        answers.invalidate(key)
        return first(key, last)
    }

    fun clear() {
        reads.changed()
        answers.invalidateAll()
    }
}
