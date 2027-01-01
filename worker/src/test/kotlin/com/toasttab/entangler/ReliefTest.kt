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
import com.toasttab.entangler.engine.Relief
import com.toasttab.entangler.engine.Spared
import com.toasttab.entangler.engine.collected
import com.toasttab.entangler.engine.collectors
import com.toasttab.entangler.engine.heapAfterCollection
import com.toasttab.entangler.engine.metaspace
import org.junit.jupiter.api.Test
import java.lang.management.MemoryUsage

private const val MEGABYTE = 1024L * 1024
private const val LIMIT = 1000 * MEGABYTE

class ReliefTest {
    private var usage: MemoryUsage? = null
    private var unloaded = 0L
    private var heap: MemoryUsage? = null
    private var collections = 0L
    private var spared = Spared(2, 0)
    private val said = mutableListOf<String>()
    private var failing: Exception? = null
    private val done = mutableListOf<String>()
    private val relief =
        Relief(
            { usage },
            { unloaded },
            { heap },
            { collections },
            { listOf("lint 3 sessions", "detekt 1 sessions") },
            {
                failing?.let { throw it }
                done += "trimmed"
            },
            { spared.also { done += "shed" } },
            said::add,
        )

    private fun at(megabytes: Long, limit: Long = LIMIT) {
        usage = MemoryUsage(0, megabytes * MEGABYTE, megabytes * MEGABYTE, limit)
        relief.check()
    }

    private fun holding(megabytes: Long, collections: Long, limit: Long = LIMIT) {
        heap = MemoryUsage(0, megabytes * MEGABYTE, megabytes * MEGABYTE, limit)
        this.collections = collections
        relief.check()
    }

    @Test
    fun `above 80 percent heap usage after GC, closes idle sessions but no class loaders regardless of metaspace usage`() {
        holding(799, 1)
        val within = done.toList()
        holding(801, 2)

        assertThat(within).isEmpty()
        assertThat(done).containsExactly("trimmed")
        assertThat(said)
            .containsExactly(
                "the heap held 801 of 1000 MB after it was last collected, so the sessions nothing is using were closed " +
                    "(kept before: lint 3 sessions, detekt 1 sessions), and are after each collection that leaves it so"
            )
    }

    @Test
    fun `closes sessions again only after another GC above 80 percent and logs again only after a dip below it`() {
        holding(850, 1)
        holding(900, 1)
        val uncollected = done.toList()
        holding(900, 2)
        val collected = done.toList()
        holding(700, 3)
        holding(850, 3)

        assertThat(uncollected).containsExactly("trimmed")
        assertThat(collected).containsExactly("trimmed", "trimmed")
        assertThat(done).containsExactly("trimmed", "trimmed", "trimmed")
        assertThat(said.map { it.substringBefore(" after") }).containsExactly("the heap held 850 of 1000 MB", "the heap held 850 of 1000 MB")
    }

    @Test
    fun `logs a failed heap cleanup once and retries on the next check even without another GC`() {
        failing = IllegalStateException("a session would not close")
        holding(850, 1)
        holding(860, 1)
        failing = null
        holding(870, 1)

        assertThat(done).containsExactly("trimmed")
        assertThat(said.map { it.substringBefore(" (kept") })
            .containsExactly(
                "the heap held 850 of 1000 MB after it was last collected and releasing it failed, which is tried again: " +
                    "java.lang.IllegalStateException: a session would not close",
                "the heap held 870 of 1000 MB after it was last collected, so the sessions nothing is using were closed",
            )
            .inOrder()
    }

    @Test
    fun `heap and metaspace trigger cleanup independently when both are low on space after GC`() {
        at(850)
        holding(850, 1)

        assertThat(done).containsExactly("trimmed", "shed", "trimmed").inOrder()
        assertThat(
            said.map {
                it.substringBefore(" MB")
            }
        ).containsExactly("class metadata is at 850 of 1000", "the heap held 850 of 1000").inOrder()
    }

    @Test
    fun `skips heap cleanup if the JVM has no heap limit or no post-GC usage data`() {
        holding(900, 1, -1)
        heap = null
        relief.check()

        assertThat(done).isEmpty()
    }

    @Test
    fun `the current JVM reports a GC count and post-GC heap usage within its limit`() {
        val heap = heapAfterCollection(collectors())

        assertThat(collected()).isAtLeast(0)
        assertThat(heap?.used ?: 0).isAtMost(heap?.max ?: 0)
    }

    @Test
    fun `post-GC heap usage is unknown when no collector reports it`() {
        assertThat(heapAfterCollection(emptyList())).isNull()
    }

    @Test
    fun `releases nothing while metaspace usage is at or below 80 percent`() {
        at(799)

        assertThat(done).isEmpty()
        assertThat(said).isEmpty()
    }

    @Test
    fun `above 80 percent metaspace usage, releases sessions and class loaders and logs what was kept`() {
        at(800)

        assertThat(done).containsExactly("trimmed", "shed").inOrder()
        assertThat(said).containsExactly(
            "class metadata is at 800 of 1000 MB, so the sessions nothing is using were closed " +
                "(kept before: lint 3 sessions, detekt 1 sessions), and 2 tool class loaders"
        )
    }

    @Test
    fun `logs a failed release once and retries on the next check even if the JVM unloaded no classes`() {
        failing = IllegalStateException("a session would not close")
        at(850)
        at(860)
        failing = null
        at(870)

        assertThat(done).containsExactly("trimmed", "shed").inOrder()
        assertThat(said)
            .containsExactly(
                "class metadata is at 850 of 1000 MB and releasing it failed, which is tried again: " +
                    "java.lang.IllegalStateException: a session would not close",
                "class metadata is at 870 of 1000 MB, so the sessions nothing is using were closed " +
                    "(kept before: lint 3 sessions, detekt 1 sessions), and 2 tool class loaders",
            )
            .inOrder()
    }

    @Test
    fun `releases nothing more until the JVM unloads classes even if metadata usage grows`() {
        at(850)
        at(900)
        at(990)

        assertThat(done).containsExactly("trimmed", "shed").inOrder()
        assertThat(said).hasSize(1)
    }

    @Test
    fun `logs what it releases if metadata usage still exceeds 80 percent after class unloading`() {
        at(850)
        unloaded = 40
        at(820)
        at(990)

        assertThat(done).hasSize(4)
        assertThat(said).hasSize(2)
        assertThat(said.last()).contains("The JVM has unloaded classes since and it is still that much. A worker that runs out ends at once")
        assertThat(said.last()).contains("what each session's files held before, what each agent was told, and holds")
    }

    @Test
    fun `logs how many loaders were kept because they were requested since the last cleanup`() {
        spared = Spared(1, 3)

        at(850)

        assertThat(
            said.single()
        ).endsWith("and 1 tool class loaders, leaving 3 that requests have asked for since class metadata was last released")
    }

    @Test
    fun `logs once when no more loaders can be closed while metadata pressure persists`() {
        spared = Spared(0, 3)

        at(850)
        unloaded = 40
        at(860)
        unloaded = 80
        at(870)

        assertThat(done).hasSize(6)
        assertThat(said.single()).endsWith(
            "and no tool class loader: requests have asked for all 3 since class metadata was last released, and one closed now " +
                "would be loaded a second time before the JVM unloads the first. Closed sessions free next to no class " +
                "metadata, so nothing here can release more while every loader is asked for"
        )
    }

    @Test
    fun `logs a loader closure again after attempts that closed none`() {
        spared = Spared(0, 3)
        at(850)
        unloaded = 40
        at(860)
        spared = Spared(1, 2)
        unloaded = 80

        at(870)

        assertThat(said).hasSize(2)
        assertThat(said.last()).contains("and 1 tool class loaders, leaving 2 that requests have asked for")
    }

    @Test
    fun `resets cleanup when metaspace drops below 80 percent and runs it again above 80 percent`() {
        at(900)
        at(100)
        at(850)

        assertThat(said).hasSize(2)
        assertThat(said.last()).endsWith("and 2 tool class loaders")
    }

    @Test
    fun `releases nothing if the JVM has no metaspace limit or reports no usage`() {
        at(900, -1)
        usage = null
        relief.check()

        assertThat(done).isEmpty()
    }

    @Test
    fun `this JVM reports metaspace usage`() {
        assertThat(checkNotNull(metaspace()).used).isGreaterThan(0)
    }
}
