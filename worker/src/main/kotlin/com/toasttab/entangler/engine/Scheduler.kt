package com.toasttab.entangler.engine

import com.toasttab.entangler.Stats
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.sha256
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal class Scheduler(
    private val analyzers: List<Analyzer>,
    private val cache: ResultCache,
    private val buildStamp: String,
    private val executor: Executor,
    private val stats: Stats,
    private val history: SessionHistory,
    private val onError: (String, Throwable) -> Unit,
) {
    private val lastCheck = AtomicReference(monotonic())
    private val unfinished = AtomicInteger()

    val ids: List<String> = analyzers.map { it.id }

    fun submit(target: Target, only: Collection<String> = ids): Map<String, CompletableFuture<Analysis>> {
        stats.record("content bytes", target.content.length.toLong())
        val now = monotonic()
        stats.record("gap before a check µs", now - lastCheck.getAndSet(now))
        stats.record("jobs under way at a check", unfinished.get().toLong())
        return analyzers.filter {
            it.id in only
        }.mapNotNull { analyzer -> submit(analyzer, target)?.let { analyzer.id to it } }.toMap()
    }

    fun underWay(): Int =
        unfinished.get()

    fun trim(idle: Duration, keep: Int) {
        for (analyzer in analyzers) {
            try {
                analyzer.trim(idle, keep)
            } catch (failure: Exception) {
                onError("${analyzer.id} trim", failure)
            }
        }
    }

    fun kept(): List<String> =
        analyzers.mapNotNull { analyzer -> runCatching { analyzer.kept() }.getOrNull()?.let { "${analyzer.id} $it" } }

    private fun submit(analyzer: Analyzer, target: Target): CompletableFuture<Analysis>? {
        val asked = monotonic()
        val plan =
            try {
                analyzer.plan(target)
            } catch (failure: Exception) {
                onError("${analyzer.id} plan", failure)
                Plan.Skip("plan", "plan failed: ${failure.message}")
            }
        stats.record("plan µs|${analyzer.id}", monotonic() - asked)
        return when (plan) {
            Plan.NotApplicable -> null

            is Plan.Skip -> answered(
                analyzer,
                "skipped, ${plan.code}",
                CompletableFuture.completedFuture(Analysis(Outcome.SKIPPED, emptyList(), plan.reason, Duration.ZERO, false))
            )

            is Plan.Run -> run(analyzer, target, plan)
        }
    }

    private fun run(analyzer: Analyzer, target: Target, plan: Plan.Run): CompletableFuture<Analysis> {
        val key = sha256("$buildStamp|${analyzer.id}|${plan.fingerprint}|${target.relPath}|${target.hash}")
        cache.known(key)?.let { return answered(analyzer, if (it.isDone) "from memory" else "shared a run", it) }
        return answered(analyzer, "ran", cache.begin(key) { fly(analyzer, target, key, plan) })
    }

    private fun fly(analyzer: Analyzer, target: Target, key: String, plan: Plan.Run): CompletableFuture<Analysis> {
        val flight = CompletableFuture<Analysis>()
        val queued = monotonic()
        unfinished.incrementAndGet()
        executor.execute {
            stats.record("wait for a thread µs|${analyzer.id}", monotonic() - queued)
            val analysis = analyze(analyzer, target, plan)
            stats.record(
                "analysis µs|${analyzer.id}|${analysis.outcome}|${if (analysis.cold) "new session" else "kept session"}",
                analysis.took
            )
            if (plan.session != null && plan.purpose != null) {
                history.note(plan.session, plan.purpose, analysis.cold)?.let { why -> stats.record("sessions built|${analyzer.id}|$why", 1) }
            }
            try {
                cache.finish(key, analysis)
            } finally {
                unfinished.decrementAndGet()
                flight.complete(analysis)
            }
        }
        return flight
    }

    private fun analyze(analyzer: Analyzer, target: Target, plan: Plan.Run): Analysis =
        try {
            plan.body()
        } catch (failure: Throwable) {
            onError("${analyzer.id} on ${target.relPath}", failure)
            Analysis(Outcome.FAILED, emptyList(), failure.toString().take(300), Duration.ZERO, false)
        }

    private fun answered(analyzer: Analyzer, how: String, result: CompletableFuture<Analysis>): CompletableFuture<Analysis> {
        stats.record("requests|${analyzer.id}|$how", 1)
        return result
    }
}
