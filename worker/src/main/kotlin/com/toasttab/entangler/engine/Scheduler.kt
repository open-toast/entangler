package com.toasttab.entangler.engine

import com.toasttab.entangler.sha256
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

private const val BACKLOG_LIMIT = 48

internal class Scheduler(
    private val analyzers: List<Analyzer>,
    private val cache: ResultCache,
    private val buildStamp: String,
    private val pool: Pool,
    private val onError: (String, Throwable) -> Unit,
) {
    private class Flight(val future: CompletableFuture<Analysis>, val job: Pool.Job)

    private val inFlight = ConcurrentHashMap<String, Flight>()

    val ids: List<String> = analyzers.map { it.id }

    fun submit(target: Target, priority: Int): Map<String, CompletableFuture<Analysis>> =
        analyzers.mapNotNull { analyzer -> submit(analyzer, target, priority)?.let { analyzer.id to it } }.toMap()

    fun trim(idleMillis: Long, keep: Int) {
        for (analyzer in analyzers) {
            try {
                analyzer.trim(idleMillis, keep)
            } catch (failure: Exception) {
                onError("${analyzer.id} trim", failure)
            }
        }
    }

    fun kept(): List<String> =
        analyzers.mapNotNull { analyzer -> runCatching { analyzer.kept() }.getOrNull()?.let { "${analyzer.id} $it" } }

    private fun submit(analyzer: Analyzer, target: Target, priority: Int): CompletableFuture<Analysis>? {
        val plan =
            try {
                analyzer.plan(target)
            } catch (failure: Exception) {
                onError("${analyzer.id} plan", failure)
                Plan.Skip("plan failed: ${failure.message}")
            }
        return when (plan) {
            Plan.NotApplicable -> null
            is Plan.Skip -> CompletableFuture.completedFuture(Analysis(Outcome.SKIPPED, emptyList(), plan.reason, 0, false))
            is Plan.Run -> run(analyzer, target, plan, priority)
        }
    }

    private fun run(analyzer: Analyzer, target: Target, plan: Plan.Run, priority: Int): CompletableFuture<Analysis> {
        val key = sha256("$buildStamp|${analyzer.id}|${plan.fingerprint}|${target.relPath}|${target.hash}")
        val known = inFlight[key]
        if (known == null) {
            cache.get(key)?.let { return CompletableFuture.completedFuture(it) }
            if (priority >= SPECULATIVE && pool.backlog() > BACKLOG_LIMIT) {
                return CompletableFuture.completedFuture(Analysis(Outcome.SKIPPED, emptyList(), "backlog", 0, false))
            }
        }
        val flight =
            known ?: inFlight.computeIfAbsent(key) {
                val future = CompletableFuture<Analysis>()
                Flight(future, pool.submit(priority, plan.lane) { future.complete(finish(analyzer, key, plan)) })
            }
        pool.promote(flight.job, priority)
        return flight.future
    }

    private fun finish(analyzer: Analyzer, key: String, plan: Plan.Run): Analysis {
        val analysis =
            try {
                plan.body()
            } catch (failure: Throwable) {
                onError(analyzer.id, failure)
                Analysis(Outcome.FAILED, emptyList(), failure.toString().take(300), 0, false)
            }
        cache.put(key, analysis)
        inFlight.remove(key)
        return analysis
    }
}
