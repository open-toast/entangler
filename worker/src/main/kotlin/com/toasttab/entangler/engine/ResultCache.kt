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

package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.analyzer.api.Outcome
import java.util.concurrent.CompletableFuture

internal class ResultCache(
    memoryLimit: Int
) {
    private val memory =
        Caffeine
            .newBuilder()
            .maximumSize(
                memoryLimit.toLong()
            )
            .executor(Runnable::run)
            .recordStats()
            .buildAsync<String, Analysis>()

    fun known(key: String): CompletableFuture<Analysis>? =
        memory.getIfPresent(key)

    fun begin(key: String, start: () -> CompletableFuture<Analysis>): CompletableFuture<Analysis> =
        memory.get(key) { _, _ -> start() }

    fun finish(key: String, analysis: Analysis) {
        if (analysis.verdict.outcome == Outcome.FAILED) {
            memory.synchronous().invalidate(key)
        } else {
            memory.put(key, CompletableFuture.completedFuture(analysis.asCached()))
        }
    }

    fun forget(key: String) {
        memory.synchronous().invalidate(key)
    }

    fun inMemory(): String {
        val results = memory.synchronous()
        results.cleanUp()
        return "${results.estimatedSize()} results in memory (${results.stats().evictionCount()} evicted)"
    }
}
