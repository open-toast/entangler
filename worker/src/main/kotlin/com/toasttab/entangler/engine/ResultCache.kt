package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.analyzer.api.Outcome
import java.util.concurrent.CompletableFuture

internal class ResultCache(
    memoryLimit: Int
) {
    private val memory = Caffeine.newBuilder().maximumSize(
        memoryLimit.toLong()
    ).executor(Runnable::run).recordStats().buildAsync<String, Analysis>()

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

    fun inMemory(): String {
        val results = memory.synchronous()
        results.cleanUp()
        return "${results.estimatedSize()} results in memory (${results.stats().evictionCount()} evicted)"
    }
}
