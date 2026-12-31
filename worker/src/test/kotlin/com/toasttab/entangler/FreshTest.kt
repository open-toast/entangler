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
import java.time.Duration

class FreshTest {
    private val reads = mutableListOf<String>()
    private val fresh = Fresh<String, Int>(Duration.ZERO)

    private fun read(key: String): Int =
        fresh.get(key) {
            reads += it
            reads.size
        }

    @Test
    fun `a thread reuses the same answer while bound to a span`() {
        val span = Span()

        val within = span.during { listOf(read("a"), read("a"), read("b")) }
        val outside = read("a")
        val again = span.during { read("a") }

        assertThat(within).containsExactly(1, 1, 2).inOrder()
        assertThat(outside).isEqualTo(3)
        assertThat(again).isEqualTo(1)
    }

    @Test
    fun `reads in a closed span return fresh results without caching`() {
        val span = Span()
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
        val span = Span()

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
        val span = Span()
        val released = mutableListOf<String>()
        span.onClose { released += "before" }
        span.during { read("a") }

        span.close()
        span.onClose { released += "after" }
        val later = span.during { listOf(read("a"), read("a")) }

        assertThat(span.open).isFalse()
        assertThat(span.during { Span.current() }).isNull()
        assertThat(later).containsExactly(2, 3).inOrder()
        assertThat(released).containsExactly("before", "after").inOrder()
    }

    @Test
    fun `a nested span counts separately and restores the outer span on exit`() {
        val outer = Span()
        val inner = Span()

        val bound =
            outer.during {
                val within = inner.during { Span.current() }
                inner.count("plans")
                inner.count("plans")
                listOf(within, Span.current())
            }

        assertThat(bound).containsExactly(inner, outer).inOrder()
        assertThat(Span.current()).isNull()
        assertThat(inner.counted("plans")).isEqualTo(2)
        assertThat(outer.counted("plans")).isEqualTo(0)
    }
}
