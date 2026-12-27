package com.toasttab.entangler.engine

import com.toasttab.entangler.Stats
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.sha256
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

internal class Scheduler(
    private val analyzers: List<Analyzer>,
    private val cache: ResultCache,
    private val warmUpRuns: Int,
    private val stats: Stats,
    private val history: SessionHistory,
    private val onError: (String, Throwable) -> Unit,
) {
    private class Started(
        val what: String,
        @Volatile var at: Duration
    )

    private val executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("analysis-", 1).factory())
    private val lastCheck = AtomicReference(monotonic())
    private val unfinished = ConcurrentHashMap.newKeySet<Started>()
    private val warmed = ConcurrentHashMap.newKeySet<String>()

    val ids: List<String> = analyzers.map { it.id }

    fun submit(target: Target, only: Collection<String> = ids): Map<String, CompletableFuture<Analysis>> {
        stats.record("content bytes", target.content.length.toLong())
        val now = monotonic()
        stats.record("gap before a check µs", now - lastCheck.getAndSet(now))
        stats.record("jobs under way at a check", unfinished.size.toLong())
        return analyzers.filter {
            it.id in only
        }.mapNotNull { analyzer -> submit(analyzer, target)?.let { analyzer.id to it } }.toMap()
    }

    fun underWay(): Int =
        unfinished.size

    fun stalled(limit: Duration): String? =
        unfinished.firstOrNull { monotonic() - it.at > limit }?.what

    fun trim(idle: Duration) {
        for (analyzer in analyzers) {
            try {
                analyzer.trim(idle)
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
        val key = sha256("${analyzer.id}|${plan.fingerprint}|${target.relPath}|${target.hash}")
        cache.known(key)?.let { return answered(analyzer, if (it.isDone) "from memory" else "shared a run", it) }
        var began = false
        val result = cache.begin(key) { fly(analyzer, target, key, plan).also { began = true } }
        return answered(analyzer, if (began) "ran" else "shared a run", result)
    }

    private fun fly(analyzer: Analyzer, target: Target, key: String, plan: Plan.Run): CompletableFuture<Analysis> {
        val flight = CompletableFuture<Analysis>()
        val started = Started("${analyzer.id} on ${target.relPath}", monotonic())
        unfinished += started
        executor.execute {
            try {
                stats.record("wait for a thread µs|${analyzer.id}", monotonic() - started.at)
                val analysis = analyze(analyzer, target, plan)
                try {
                    stats.record(
                        "analysis µs|${analyzer.id}|${analysis.outcome}|${if (analysis.cold) "new session" else "kept session"}",
                        analysis.took
                    )
                    if (plan.session != null && plan.purpose != null) {
                        history.note(plan.session, plan.purpose, analysis.cold)?.let { why ->
                            stats.record("sessions built|${analyzer.id}|$why", 1)
                        }
                    }
                    cache.finish(key, analysis)
                } finally {
                    flight.complete(analysis)
                }
                if (warmUpRuns > 0 && analysis.outcome == Outcome.OK && target.relPath.endsWith(".kt") && warmed.add(analyzer.id)) {
                    repeat(warmUpRuns) {
                        started.at = monotonic()
                        attempt(plan.body)
                    }
                }
            } finally {
                unfinished -= started
            }
        }
        return flight
    }

    private fun analyze(analyzer: Analyzer, target: Target, plan: Plan.Run): Analysis {
        val started = monotonic()
        val verdict =
            try {
                plan.body()
            } catch (failure: Throwable) {
                attempt { onError("${analyzer.id} on ${target.relPath}", failure) }
                Verdict(Outcome.FAILED, emptyList(), failure.toString().take(300))
            }
        return Analysis(verdict.outcome, verdict.findings, verdict.note, monotonic() - started, false, verdict.cold, verdict.errors)
    }

    /** If [block] throws past this point, the scheduler can wait forever for the run's thread to mark it finished. */
    private inline fun attempt(block: () -> Any?) {
        try {
            val _ = block()
        } catch (_: Throwable) {
        }
    }

    private fun answered(analyzer: Analyzer, how: String, result: CompletableFuture<Analysis>): CompletableFuture<Analysis> {
        stats.record("requests|${analyzer.id}|$how", 1)
        return result
    }
}
