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
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private val INTERVAL = Duration.ofMillis(20)

class RefreshedTest {
    private val later = mutableListOf<Runnable>()
    private val reads = mutableListOf<Pair<String, Int?>>()
    private var now = Duration.ZERO

    private fun counting(refresher: Executor): Refreshed<String, Int> =
        Refreshed(INTERVAL, UNUSED, refresher, { now }) { key, last ->
            reads += key to last
            (last ?: 0) + 1
        }

    @Test
    fun `reads a key once and reuses the value within the refresh interval`() {
        val refreshed = counting(later::add)

        assertThat(refreshed.get("a")).isEqualTo(1)
        assertThat(refreshed.get("a")).isEqualTo(1)
        assertThat(refreshed.get("b")).isEqualTo(1)

        assertThat(reads).containsExactly("a" to null, "b" to null).inOrder()
    }

    @Test
    fun `returns the old value while refreshing after the interval and the new value on the next request`() {
        val refreshed = counting(later::add)
        refreshed.get("a")
        now += INTERVAL.multipliedBy(2)

        val stale = refreshed.get("a")
        val again = refreshed.get("a")
        later.toList().forEach(Runnable::run)

        assertThat(stale).isEqualTo(1)
        assertThat(again).isEqualTo(1)
        assertThat(refreshed.get("a")).isEqualTo(2)
        assertThat(reads).containsExactly("a" to null, "a" to 1).inOrder()
    }

    @Test
    fun `returns the fresh value when the refresh runs inline after the interval`() {
        val refreshed = counting(Runnable::run)
        refreshed.get("a")
        now += INTERVAL.multipliedBy(2)

        assertThat(refreshed.get("a")).isEqualTo(2)
    }

    @Test
    fun `next request reads from scratch after the cached value expires from disuse`() {
        val refreshed =
            Refreshed<String, Int>(Duration.ofMinutes(1), INTERVAL, Runnable::run, { now }) { key, last ->
                reads += key to last
                (last ?: 0) + 1
            }
        refreshed.get("a")
        now += INTERVAL.multipliedBy(3)

        assertThat(refreshed.get("a")).isEqualTo(1)
        assertThat(reads).containsExactly("a" to null, "a" to null).inOrder()
    }

    @Test
    fun `keeps the last value when a refresh fails`() {
        var failing = false
        val refreshed =
            Refreshed<String, Int>(INTERVAL, UNUSED, Runnable::run, { now }) { _, last ->
                check(!failing) { "cannot be read" }
                (last ?: 0) + 1
            }
        refreshed.get("a")
        now += INTERVAL.multipliedBy(2)
        failing = true

        assertThat(refreshed.get("a")).isEqualTo(1)
        failing = false
        now += INTERVAL.multipliedBy(2)
        assertThat(refreshed.get("a")).isEqualTo(2)
    }

    @Test
    fun `reads from scratch on the first request after clearing the cache`() {
        val refreshed = counting(later::add)
        refreshed.get("a")

        refreshed.clear()

        assertThat(refreshed.get("a")).isEqualTo(1)
        assertThat(reads).containsExactly("a" to null, "a" to null)
    }

    @Test
    @Timeout(60)
    fun `the first read serves concurrent requests for the same key without blocking other keys`() {
        val held = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val refreshed =
            Refreshed<String, Int>(INTERVAL, UNUSED, later::add, { now }) { key, _ ->
                if (key == "slow") {
                    begun.countDown()
                    held.await()
                }
                key.length
            }
        val slow = CompletableFuture.supplyAsync { refreshed.get("slow") }
        begun.await()

        val others = CompletableFuture.supplyAsync { (1..KEYS).map { refreshed.get("key $it") } }
        val answered = runCatching { others.get(WAIT, TimeUnit.SECONDS) }
        val same = CompletableFuture.supplyAsync { refreshed.get("slow") }
        held.countDown()

        assertThat(answered.getOrThrow()).hasSize(KEYS)
        assertThat(listOf(slow.join(), same.join())).containsExactly(4, 4)
    }

    @Test
    @Timeout(60)
    fun `a first request paused anywhere before reading reuses a concurrent read of the same key`() {
        val reading = ThreadLocal<() -> Int>()
        val refreshed = Refreshed<Stalling, Int>(Duration.ofHours(1), UNUSED, later::add, { now }) { _, _ -> reading.get()() }

        val seen =
            stalled(read = false) { key, read ->
                reading.set(read)
                refreshed.get(key)
            }

        assertThat(seen.distinct()).containsExactly(listOf(1, 1, 1))
    }

    @Test
    @Timeout(60)
    fun `a refresh during the first read reads the key once more and caches the new result`() {
        val held = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val read = AtomicInteger()
        val refreshed =
            Refreshed<String, Int>(INTERVAL, UNUSED, later::add, { now }) { _, _ ->
                read.incrementAndGet().also {
                    if (it == 1) {
                        begun.countDown()
                        held.await()
                    }
                }
            }
        val first = CompletableFuture.supplyAsync { refreshed.get("a") }
        begun.await()

        val again = CompletableFuture.supplyAsync { refreshed.again("a") }
        val reread = runCatching { again.get(WAIT, TimeUnit.SECONDS) }
        held.countDown()

        assertThat(reread.getOrThrow()).isEqualTo(2)
        assertThat(first.join()).isEqualTo(1)
        assertThat(refreshed.get("a")).isEqualTo(2)
    }

    @Test
    fun `renewed reuses a fresh result and reads from scratch when stale`() {
        val refreshed = counting(later::add)
        refreshed.get("a")

        val kept = refreshed.renewed("a") { it != 1 }
        val read = refreshed.renewed("a") { it == 1 }

        assertThat(listOf(kept, read, refreshed.get("a"))).containsExactly(1, 1, 1).inOrder()
        assertThat(reads).containsExactly("a" to null, "a" to null)
    }

    @Test
    @Timeout(60)
    fun `renewed waits for an ongoing read of the same key when the cached result is stale`() {
        val held = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val read = AtomicInteger()
        val refreshed =
            Refreshed<String, Int>(Duration.ofHours(1), UNUSED, later::add, { now }) { _, _ ->
                read.incrementAndGet().also {
                    if (it == 2) {
                        begun.countDown()
                        held.await()
                    }
                }
            }
        refreshed.get("a")
        val first = CompletableFuture.supplyAsync { refreshed.renewed("a") { it == 1 } }
        begun.await()

        val second = CompletableFuture.supplyAsync { refreshed.renewed("a") { it == 1 } }
        held.countDown()

        assertThat(listOf(first.join(), second.join(), refreshed.get("a"))).containsExactly(2, 2, 2).inOrder()
        assertThat(read.get()).isEqualTo(2)
    }

    @Test
    fun `a failed first read fails the request and the next request retries`() {
        var failing = true
        val refreshed =
            Refreshed<String, Int>(INTERVAL, UNUSED, later::add, { now }) { _, _ ->
                check(!failing) { "cannot be read" }
                7
            }

        val failed = runCatching { refreshed.get("a") }
        failing = false

        assertThat(failed.exceptionOrNull()).hasMessageThat().isEqualTo("cannot be read")
        assertThat(refreshed.get("a")).isEqualTo(7)
    }
}

private const val KEYS = 64
private const val WAIT = 20L
