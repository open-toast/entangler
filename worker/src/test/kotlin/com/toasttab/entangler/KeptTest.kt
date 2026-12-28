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
import java.time.Duration

class KeptTest {
    private var now = Duration.ZERO
    private val reads = mutableListOf<Pair<String, Int?>>()
    private val dropped = mutableListOf<String>()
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
