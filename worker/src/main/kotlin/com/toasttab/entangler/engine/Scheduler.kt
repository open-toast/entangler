package com.toasttab.entangler.engine

import com.toasttab.entangler.sha256
import java.util.concurrent.CompletableFuture

private const val BACKLOG_LIMIT = 48

internal class Scheduler(
    private val analyzers: List<Analyzer>,
    private val cache: ResultCache,
    private val buildStamp: String,
    private val pool: Pool,
    private val onError: (String, Throwable) -> Unit,
) {
    private class Flight : CompletableFuture<Analysis>() {
        lateinit var job: Pool.Job
    }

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
        val known = cache.known(key)
        if (known != null) {
            if (known is Flight) {
                pool.promote(known.job, priority)
            }
            return known
        }
        cache.stored(key)?.let { return CompletableFuture.completedFuture(it) }
        if (priority >= SPECULATIVE && pool.backlog() > BACKLOG_LIMIT) {
            return CompletableFuture.completedFuture(Analysis(Outcome.SKIPPED, emptyList(), "backlog", 0, false))
        }
        val flight = cache.begin(key) { fly(analyzer, key, plan, priority) }
        if (flight is Flight) {
            pool.promote(flight.job, priority)
        }
        return flight
    }

    private fun fly(analyzer: Analyzer, key: String, plan: Plan.Run, priority: Int): Flight {
        val flight = Flight()
        flight.job =
            pool.submit(priority, plan.lane) {
                val analysis = analyze(analyzer, plan)
                try {
                    cache.finish(key, analysis)
                } finally {
                    flight.complete(analysis)
                }
            }
        return flight
    }

    private fun analyze(analyzer: Analyzer, plan: Plan.Run): Analysis =
        try {
            plan.body()
        } catch (failure: Throwable) {
            onError(analyzer.id, failure)
            Analysis(Outcome.FAILED, emptyList(), failure.toString().take(300), 0, false)
        }
}
