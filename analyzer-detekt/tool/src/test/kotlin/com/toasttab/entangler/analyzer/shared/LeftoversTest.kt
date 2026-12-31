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

package com.toasttab.entangler.analyzer.shared

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

private val NAMES = listOf("lightClassCache", "psiLightClassCache")

private class FakeCache

private class Known {
    @Suppress("unused")
    private val psiLightClassCache = FakeCache()
}

private class Uncached {
    @Suppress("unused")
    private val provider = "provider"
}

private class Renamed {
    @Suppress("unused")
    private val laterCache = FakeCache()
}

class LeftoversTest {
    @Test
    fun `finds compiler light class caches by known field names`() {
        assertThat(Leftovers.lightClassCaches(Known(), NAMES).map { it.javaClass }).containsExactly(FakeCache::class.java)
    }

    @Test
    fun `a compiler with no cache fields needs no light class cleanup`() {
        assertThat(Leftovers.lightClassCaches(Uncached(), NAMES)).isEmpty()
    }

    @Test
    fun `cannot clear light classes when no compiler cache field has a known name`() {
        val failure = assertThrows<IllegalStateException> { Leftovers.lightClassCaches(Renamed(), NAMES) }

        assertThat(failure).hasMessageThat().contains("none of [lightClassCache, psiLightClassCache] among [laterCache]")
    }
}
