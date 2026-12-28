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
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.ResultCache
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CompletableFuture

private const val MEMORY_LIMIT = 20

private val FOUND =
    Analysis(
        Verdict(Outcome.OK, listOf(Finding("detekt", "MagicNumber", "This expression contains a magic number.", 7, 12)), "one finding"),
        Duration.ofMillis(1),
        false
    )
private val CLEAN = Analysis(Verdict(Outcome.OK, emptyList()), Duration.ofMillis(1), false)

class ResultCacheTest {
    @Test
    fun `concurrent requests for the same key share one computation`() {
        val cache = ResultCache(10)
        val running = CompletableFuture<Analysis>()

        val first = cache.begin(sha256("a")) { running }
        val second = cache.begin(sha256("a")) { CompletableFuture() }

        assertThat(first).isSameInstanceAs(running)
        assertThat(second).isSameInstanceAs(running)
        assertThat(cache.known(sha256("a"))).isSameInstanceAs(running)
    }

    @Test
    fun `a cached result replaces the completed computation`() {
        val cache = ResultCache(10)
        cache.begin(sha256("a")) { CompletableFuture() }

        cache.finish(sha256("a"), FOUND)

        val found = cache.known(sha256("a"))!!.join()
        assertThat(found.cached).isTrue()
        assertThat(found.verdict).isSameInstanceAs(FOUND.verdict)
    }

    @Test
    fun `does not cache failed results`() {
        val cache = ResultCache(10)
        cache.begin(sha256("a")) { CompletableFuture() }

        cache.finish(sha256("a"), Analysis(Verdict(Outcome.FAILED, emptyList(), "boom"), Duration.ZERO, false))

        assertThat(cache.known(sha256("a"))).isNull()
    }

    @Test
    fun `the memory cache stays within its result limit`() {
        val cache = ResultCache(MEMORY_LIMIT)
        val keys = List(MEMORY_LIMIT * 10) { sha256("key $it") }
        keys.forEach { cache.finish(it, CLEAN) }

        val kept = keys.count { cache.known(it) != null }

        assertThat(1..MEMORY_LIMIT).contains(kept)
    }
}
