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

import com.github.benmanes.caffeine.cache.Scheduler
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class KeptTest {
    private var now = Duration.ZERO
    private val reads = CopyOnWriteArrayList<Pair<String, Int?>>()
    private val dropped = mutableListOf<String>()

    @Volatile
    private var during: () -> Unit = {}
    private val kept =
        Kept<String, Int>(
            Duration.ofMinutes(30),
            { now },
            Scheduler.disabledScheduler(),
            { key, last ->
                reads += key to last
                during()
                reads.size
            },
            { dropped += it },
        )

    @Test
    fun `reads once and keeps the cached value regardless of age`() {
        val first = kept.get("a")
        now += Duration.ofMinutes(20)

        assertThat(kept.get("a")).isEqualTo(first)
        assertThat(reads).containsExactly("a" to null)
    }

    @Test
    fun `known returns the cached value until invalidation without triggering a read`() {
        val unread = kept.known("a")
        val first = kept.get("a")
        val read = kept.known("a")
        kept.changed("a")

        assertThat(unread).isNull()
        assertThat(read).isEqualTo(first)
        assertThat(kept.known("a")).isNull()
        assertThat(reads).containsExactly("a" to null)
    }

    @Test
    fun `passes the cached value to the next read after a key changes`() {
        kept.get("a")
        kept.get("b")

        kept.changed("a")

        assertThat(kept.get("a")).isEqualTo(3)
        assertThat(kept.get("b")).isEqualTo(2)
        assertThat(reads).containsExactly("a" to null, "b" to null, "a" to 1).inOrder()
    }

    @Test
    fun `a change during a read forces another read on the next request`() {
        kept.get("a")
        kept.changed("a")
        during = { kept.changed("a") }
        kept.get("a")
        during = {}

        assertThat(kept.get("a")).isEqualTo(3)
        assertThat(kept.get("a")).isEqualTo(3)
    }

    @Test
    fun `reads different keys concurrently even when their hashes match`() {
        val begun = CountDownLatch(1)
        val release = CountDownLatch(1)
        during = {
            begun.countDown()
            release.await()
        }
        val slow = CompletableFuture.supplyAsync { kept.get("Aa") }
        begun.await()
        during = {}

        val other = CompletableFuture.supplyAsync { kept.get("BB") }.get(30, TimeUnit.SECONDS)
        release.countDown()

        assertThat("Aa".hashCode()).isEqualTo("BB".hashCode())
        assertThat(other).isEqualTo(2)
        assertThat(slow.get(30, TimeUnit.SECONDS)).isEqualTo(2)
        assertThat(reads).containsExactly("Aa" to null, "BB" to null).inOrder()
    }

    @Test
    fun `concurrent requests for the same key share one read and its result`() {
        val begun = CountDownLatch(1)
        val release = CountDownLatch(1)
        during = {
            begun.countDown()
            release.await()
        }
        val first = CompletableFuture.supplyAsync { kept.get("a") }
        begun.await()
        val second = CompletableFuture.supplyAsync { kept.get("a") }

        release.countDown()

        assertThat(listOf(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS))).containsExactly(1, 1)
        assertThat(reads).containsExactly("a" to null)
    }

    @Test
    fun `a failed read fails all waiters and the next request retries`() {
        during = { error("unreadable") }

        val failure = assertThrows<IllegalStateException> { kept.get("a") }
        during = {}

        assertThat(failure).hasMessageThat().isEqualTo("unreadable")
        assertThat(kept.get("a")).isEqualTo(2)
    }

    @Test
    fun `invalidating all keys forces a reread of each one`() {
        kept.get("a")
        kept.get("b")

        kept.changed()

        assertThat(listOf(kept.get("a"), kept.get("b"))).containsExactly(3, 4).inOrder()
    }

    @Test
    fun `evicts unused entries after the timeout and reports their keys`() {
        kept.get("a")
        kept.get("b")
        now += Duration.ofMinutes(20)
        kept.get("b")
        now += Duration.ofMinutes(20)

        kept.get("b")
        kept.get("a")

        assertThat(dropped).containsExactly("a")
        assertThat(reads).containsExactly("a" to null, "b" to null, "a" to null).inOrder()
    }
}
