package com.toasttab.entangler.engine

import com.toasttab.entangler.Metrics
import com.toasttab.entangler.sha256
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong

private const val BACKLOG_LIMIT = 48

internal class Scheduler(
    private val analyzers: List<Analyzer>,
    private val cache: ResultCache,
    private val buildStamp: String,
    private val pool: Pool,
    private val metrics: Metrics,
    private val history: SessionHistory,
    private val onError: (String, Throwable) -> Unit,
) {
    private class Flight(
        @Volatile var waitedOn: Boolean
    ) : CompletableFuture<Analysis>() {
        lateinit var job: Pool.Job
    }

    private val lastUrgent = AtomicLong(System.nanoTime())

    val ids: List<String> = analyzers.map { it.id }

    fun submit(target: Target, priority: Int, only: Collection<String> = ids): Map<String, CompletableFuture<Analysis>> {
        metrics.record("content bytes", target.content.length.toLong())
        if (priority == URGENT) {
            val now = System.nanoTime()
            metrics.record("gap before an urgent check ms", (now - lastUrgent.getAndSet(now)) / 1_000_000)
            metrics.record("jobs waiting at an urgent check", pool.backlog().toLong())
        }
        return analyzers.filter {
            it.id in only
        }.mapNotNull { analyzer -> submit(analyzer, target, priority)?.let { analyzer.id to it } }.toMap()
    }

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
        val asked = System.nanoTime()
        val plan =
            try {
                analyzer.plan(target)
            } catch (failure: Exception) {
                onError("${analyzer.id} plan", failure)
                Plan.Skip("plan", "plan failed: ${failure.message}")
            }
        metrics.record("plan µs|${analyzer.id}", (System.nanoTime() - asked) / 1_000)
        return when (plan) {
            Plan.NotApplicable -> null

            is Plan.Skip -> answered(
                analyzer,
                "skipped, ${plan.code}",
                CompletableFuture.completedFuture(Analysis(Outcome.SKIPPED, emptyList(), plan.reason, 0, false))
            )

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
            return answered(analyzer, if (known.isDone) "from memory" else "shared a run", known)
        }
        cache.stored(key)?.let { return answered(analyzer, "from disk", CompletableFuture.completedFuture(it)) }
        if (priority >= SPECULATIVE && pool.backlog() > BACKLOG_LIMIT) {
            return answered(
                analyzer,
                "skipped, backlog",
                CompletableFuture.completedFuture(Analysis(Outcome.SKIPPED, emptyList(), "backlog", 0, false))
            )
        }
        val flight = cache.begin(key) { fly(analyzer, key, plan, priority) }
        if (flight is Flight) {
            pool.promote(flight.job, priority)
            if (priority == URGENT) {
                flight.waitedOn = true
            }
        }
        return answered(analyzer, "ran", flight)
    }

    private fun fly(analyzer: Analyzer, key: String, plan: Plan.Run, priority: Int): Flight {
        val flight = Flight(priority == URGENT)
        val queued = System.nanoTime()
        flight.job =
            pool.submit(priority, plan.lane) {
                metrics.record(
                    "wait for a thread µs|${analyzer.id}|${if (priority == URGENT) "urgent" else "speculative"}",
                    (System.nanoTime() - queued) / 1_000
                )
                val analysis = analyze(analyzer, plan)
                metrics.record(
                    "analysis µs|${analyzer.id}|${analysis.outcome}|${if (analysis.cold) "new session" else "kept session"}",
                    analysis.micros
                )
                if (plan.lane != null && plan.purpose != null) {
                    history.note(plan.lane, plan.purpose, analysis.cold)?.let { why ->
                        metrics.record("sessions built|${analyzer.id}|$why|${if (flight.waitedOn) "waited on" else "ahead of need"}", 1)
                    }
                }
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

    private fun answered(analyzer: Analyzer, how: String, result: CompletableFuture<Analysis>): CompletableFuture<Analysis> {
        metrics.record("requests|${analyzer.id}|$how", 1)
        return result
    }
}
