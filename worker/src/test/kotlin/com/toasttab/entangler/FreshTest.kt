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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal val SPANS = Spans()

class FreshTest {
    private val reads = mutableListOf<String>()
    private val fresh = Fresh<String, Int>(SPANS, Duration.ZERO)

    private fun read(key: String): Int =
        fresh.get(key) {
            reads += it
            reads.size
        }

    @Test
    fun `a span is current only for the owner that opened it`() {
        val other = Spans()
        val elsewhere = Fresh<String, Int>(other, Duration.ZERO)
        var reads = 0
        val span = SPANS.open()

        val seen = span.during { listOf(elsewhere.get("a") { ++reads }, elsewhere.get("a") { ++reads }) to other.current() }

        assertThat(seen.first).containsExactly(1, 2).inOrder()
        assertThat(seen.second).isNull()
    }

    @Test
    fun `a thread reuses the same answer while bound to a span`() {
        val span = SPANS.open()

        val within = span.during { listOf(read("a"), read("a"), read("b")) }
        val outside = read("a")
        val again = span.during { read("a") }

        assertThat(within).containsExactly(1, 1, 2).inOrder()
        assertThat(outside).isEqualTo(3)
        assertThat(again).isEqualTo(1)
    }

    @Test
    fun `reads in a closed span return fresh results without caching`() {
        val span = SPANS.open()
        span.close()

        val answers =
            listOf("a", "a").map { key ->
                fresh.within(span, key) {
                    reads += it
                    reads.size
                }
            }

        assertThat(answers).containsExactly(1, 2).inOrder()
    }

    @Test
    fun `rereads a fact within the span after a change notification`() {
        val span = SPANS.open()

        val answers =
            span.during {
                val first = read("a")
                fresh.forget("a")
                val second = listOf(read("a"), read("b"))
                fresh.clear()
                listOf(first) + second + read("b")
            }

        assertThat(answers).containsExactly(1, 2, 3, 4).inOrder()
    }

    @Test
    fun `a closed span cannot bind or cache answers`() {
        val span = SPANS.open()
        val released = mutableListOf<String>()
        span.onClose { released += "before" }
        span.during { read("a") }

        span.close()
        span.onClose { released += "after" }
        val later = span.during { listOf(read("a"), read("a")) }

        assertThat(span.open).isFalse()
        assertThat(span.during { SPANS.current() }).isNull()
        assertThat(later).containsExactly(2, 3).inOrder()
        assertThat(released).containsExactly("before", "after").inOrder()
    }

    @Test
    fun `a nested span counts separately and restores the outer span on exit`() {
        val outer = SPANS.open()
        val inner = SPANS.open()

        val bound =
            outer.during {
                val within = inner.during { SPANS.current() }
                inner.count("plans")
                inner.count("plans")
                listOf(within, SPANS.current())
            }

        assertThat(bound).containsExactly(inner, outer).inOrder()
        assertThat(SPANS.current()).isNull()
        assertThat(inner.counted("plans")).isEqualTo(2)
        assertThat(outer.counted("plans")).isEqualTo(0)
    }

    @Test
    @Timeout(60)
    fun `reading one key never blocks another key inside or outside a span`() {
        val held = CountDownLatch(1)
        val begun = CountDownLatch(2)
        val slow = { _: String ->
            begun.countDown()
            held.await()
            0
        }
        val span = SPANS.open()
        val keys = (1..KEYS).map { "key $it" }
        val outside = CompletableFuture.supplyAsync { fresh.get("slow", slow) }
        val inside = CompletableFuture.supplyAsync { span.during { fresh.get("slow within", slow) } }
        begun.await()

        val others = CompletableFuture.supplyAsync { keys.map { fresh.get(it) { 1 } } + span.during { keys.map { fresh.get(it) { 2 } } } }
        val answered = runCatching { others.get(WAIT, TimeUnit.SECONDS) }
        held.countDown()

        assertThat(answered.getOrThrow()).isEqualTo(keys.map { 1 } + keys.map { 2 })
        assertThat(listOf(outside.join(), inside.join())).containsExactly(0, 0)
    }

    @Test
    @Timeout(60)
    fun `concurrent requests for the same key share one read`() {
        val held = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val kept = Fresh<String, Int>(SPANS, Duration.ofHours(1))
        val first =
            CompletableFuture.supplyAsync {
                kept.get("a") {
                    begun.countDown()
                    held.await()
                    1
                }
            }
        begun.await()

        val second = CompletableFuture.supplyAsync { SPANS.open().during { kept.get("a") { 2 } } }
        held.countDown()

        assertThat(listOf(first.join(), second.join())).containsExactly(1, 1)
    }

    @Test
    @Timeout(60)
    fun `a change during a read forces the next request to reread the key inside or outside the span`() {
        val held = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val span = SPANS.open()
        val kept = Fresh<String, Int>(SPANS, Duration.ofHours(1))
        val first =
            CompletableFuture.supplyAsync {
                span.during {
                    kept.get("a") {
                        begun.countDown()
                        held.await()
                        1
                    }
                }
            }
        begun.await()

        val told = CompletableFuture.runAsync { kept.forget("a") }
        val forgot = runCatching { told.get(WAIT, TimeUnit.SECONDS) }
        held.countDown()

        assertThat(forgot.isSuccess).isTrue()
        assertThat(first.join()).isEqualTo(1)
        assertThat(span.during { kept.get("a") { 2 } }).isEqualTo(2)
        assertThat(kept.get("a") { 3 }).isEqualTo(2)
    }

    @Test
    @Timeout(60)
    fun `a second request in the span reuses the read even if the first request pauses anywhere after it`() {
        val span = SPANS.open()
        val spanned = Fresh<Stalling, Int>(SPANS, Duration.ZERO)

        val seen = stalled(read = true) { key, read -> spanned.within(span, key) { read() } }

        assertThat(seen.distinct()).containsExactly(listOf(1, 1, 1))
    }

    @Test
    @Timeout(60)
    fun `a request paused anywhere before reading reuses a concurrent read of the same key`() {
        val span = SPANS.open()
        val spanned = Fresh<Stalling, Int>(SPANS, Duration.ZERO)
        val kept = Fresh<Stalling, Int>(SPANS, Duration.ofHours(1))

        val within = stalled(read = false) { key, read -> spanned.within(span, key) { read() } }
        val outside = stalled(read = false) { key, read -> kept.get(key) { read() } }

        assertThat(within.distinct()).containsExactly(listOf(1, 1, 1))
        assertThat(outside.distinct()).containsExactly(listOf(1, 1, 1))
    }

    @Test
    @Timeout(60)
    fun `a failed read fails all waiters in the span and the next request retries`() {
        val held = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val span = SPANS.open()
        val first =
            CompletableFuture.supplyAsync {
                runCatching {
                    fresh.within(span, "a") {
                        begun.countDown()
                        held.await()
                        error("unreadable")
                    }
                }
            }
        begun.await()

        val second = CompletableFuture<Result<Int>>()
        val waiting = Thread { second.complete(runCatching { fresh.within(span, "a") { 2 } }) }
        waiting.start()
        while (waiting.state == Thread.State.RUNNABLE) {
            Thread.onSpinWait()
        }
        held.countDown()

        assertThat(second.join().exceptionOrNull()).hasMessageThat().isEqualTo("unreadable")
        assertThat(first.join().exceptionOrNull()).hasMessageThat().isEqualTo("unreadable")
        assertThat(fresh.within(span, "a") { 3 }).isEqualTo(3)
    }

    @Test
    fun `a failed read fails the request and the next request retries`() {
        val kept = Fresh<String, Int>(SPANS, Duration.ofHours(1))

        val failed = runCatching { kept.get("a") { error("unreadable") } }

        assertThat(failed.exceptionOrNull()).hasMessageThat().isEqualTo("unreadable")
        assertThat(kept.get("a") { 1 }).isEqualTo(1)
        assertThat(kept.get("a") { 2 }).isEqualTo(1)
    }
}

private const val KEYS = 64
private const val WAIT = 20L
