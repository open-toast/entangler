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
import com.toasttab.entangler.engine.metaspace
import org.junit.jupiter.api.Test
import java.lang.management.MemoryUsage

private const val MEGABYTE = 1024L * 1024
private const val LIMIT = 1000 * MEGABYTE

class ReliefTest {
    private var usage: MemoryUsage? = null
    private val said = mutableListOf<String>()
    private val done = mutableListOf<String>()
    private val relief =
        Relief(
            { usage },
            { listOf("lint 3 sessions", "detekt 1 sessions") },
            { done += "trimmed" },
            { 2.also { done += "shed" } },
            said::add,
        )

    private fun at(megabytes: Long, limit: Long = LIMIT) {
        usage = MemoryUsage(0, megabytes * MEGABYTE, megabytes * MEGABYTE, limit)
        relief.check()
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
    fun `releases again only when metaspace grows and logs what the worker loses if it runs out`() {
        at(850)
        at(850)
        val once = done.size
        at(900)

        assertThat(once).isEqualTo(2)
        assertThat(done).hasSize(4)
        assertThat(said.last()).contains("It grew all the same. A worker that runs out ends at once")
        assertThat(said.last()).contains("what each session's files held before, what each agent was told, and holds")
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
