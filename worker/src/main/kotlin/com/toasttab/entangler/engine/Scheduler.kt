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

import com.toasttab.entangler.Deadlines
import com.toasttab.entangler.Stats
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.NOTE_LENGTH
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.sha256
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
    private val holders: Holders,
    private val now: () -> Duration,
    private val deadlines: Deadlines,
    private val runLimit: Duration,
    private val stalled: (String) -> Unit,
    private val ended: () -> Unit,
    private val onError: (String, Throwable) -> Unit,
) {
    private inner class Started(
        val what: String
    ) {
        @Volatile
        var at = now()
            private set
        val ended = CompletableFuture<Unit>()
        private var limit = deadlines.after(runLimit) { stalled(what) }

        @Synchronized
        fun again() {
            limit.cancel()
            at = now()
            limit = deadlines.after(runLimit) { stalled(what) }
        }

        @Synchronized
        fun rest() {
            limit.cancel()
        }

        fun end() {
            ended.complete(Unit)
        }
    }

    private val executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("analysis-", 1).factory())
    private val lastCheck = AtomicReference(now())
    private val unfinished = ConcurrentHashMap.newKeySet<Started>()
    private val warmed = ConcurrentHashMap.newKeySet<String>()

    val ids: List<String> = analyzers.map { it.id }

    fun submit(target: Target, only: Collection<String> = ids, holder: String? = null): Map<String, CompletableFuture<Analysis>> {
        stats.record("content bytes", target.bytes.toLong())
        val asked = now()
        stats.record("gap before a check µs", asked - lastCheck.getAndSet(asked))
        stats.record("jobs under way at a check", unfinished.size.toLong())
        return analyzers
            .filter {
                it.id in only
            }
            .mapNotNull { analyzer -> submit(analyzer, target, holder)?.let { analyzer.id to it } }
            .toMap()
    }

    fun reading(target: Target, changed: Collection<String>): List<String> =
        analyzers.filter { analyzer -> changed.any { reads(analyzer, target, it) } }.map { it.id }

    private fun reads(analyzer: Analyzer, target: Target, changed: String): Boolean =
        try {
            analyzer.reads(target, changed)
        } catch (failure: Exception) {
            onError("${analyzer.id} reads", failure)
            true
        }

    fun released(holder: String): Int =
        close(holders.release(holder))

    fun holding(): Pair<Int, Int> =
        holders.size to holders.displaced

    private fun close(freed: Set<Holders.Held>): Int =
        freed.groupBy({ it.analyzer }, { it.environment }).entries.sumOf { (id, environments) ->
            try {
                analyzers.first { it.id == id }.release(environments)
            } catch (failure: Exception) {
                onError("$id release", failure)
                0
            }
        }

    fun underWay(): Int =
        unfinished.size

    fun settle() {
        unfinished.forEach { it.ended.join() }
    }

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

    private fun submit(analyzer: Analyzer, target: Target, holder: String?): CompletableFuture<Analysis>? =
        when (val plan = planned(analyzer, target, holder)) {
            Plan.NotApplicable -> null

            is Plan.Skip ->
                answered(
                    analyzer,
                    "skipped, ${plan.code}",
                    CompletableFuture.completedFuture(Analysis(skipped(plan), Duration.ZERO, false))
                )

            is Plan.Run -> run(analyzer, target, plan, holder)
        }

    private fun planned(analyzer: Analyzer, target: Target, holder: String?): Plan {
        val asked = now()
        val plan =
            try {
                analyzer.plan(target)
            } catch (failure: Exception) {
                onError("${analyzer.id} plan", failure)
                Plan.Skip("plan", "plan failed: ${failure.message}")
            }
        stats.record("plan µs|${analyzer.id}", now() - asked)
        val kept = (plan as? Plan.Run)?.session
        if (holder != null && kept != null) {
            close(holders.hold(holder, analyzer.id, kept.environments))
        }
        return plan
    }

    private fun skipped(plan: Plan.Skip): Verdict =
        Verdict(Outcome.SKIPPED, emptyList(), plan.reason, tasks = plan.tasks, sync = plan.sync)

    private fun run(analyzer: Analyzer, target: Target, plan: Plan.Run, holder: String?): CompletableFuture<Analysis> {
        val key = key(analyzer, target, plan)
        cache.known(key)?.let { return answered(analyzer, if (it.isDone) "from memory" else "shared a run", it) }
        var began = false
        val result = cache.begin(key) { fly(analyzer, target, key, plan, holder).also { began = true } }
        return answered(analyzer, if (began) "ran" else "shared a run", result)
    }

    private fun key(analyzer: Analyzer, target: Target, plan: Plan.Run): String =
        sha256("${analyzer.id}|${plan.fingerprint}|${target.relPath}|${target.hash}")

    private fun fly(analyzer: Analyzer, target: Target, key: String, plan: Plan.Run, holder: String?): CompletableFuture<Analysis> {
        val flight = CompletableFuture<Analysis>()
        val started = Started("${analyzer.id} on ${target.relPath}")
        unfinished += started
        executor.execute {
            try {
                attempt { stats.record("wait for a thread µs|${analyzer.id}", now() - started.at) }
                val flown =
                    try {
                        current(analyzer, target, plan, holder, started)
                    } catch (failure: Throwable) {
                        attempt { onError("${analyzer.id} on ${target.relPath}", failure) }
                        val verdict = Verdict(Outcome.FAILED, emptyList(), failure.toString().take(NOTE_LENGTH))
                        Flown(Analysis(verdict, now() - started.at, false), null)
                    }
                val analysis = flown.analysis
                try {
                    attempt {
                        stats.record(
                            "analysis µs|${analyzer.id}|${analysis.verdict.outcome}|${if (analysis.cold) "new session" else "kept session"}",
                            analysis.took
                        )
                    }
                    attempt {
                        flown.plan?.session?.let { session ->
                            history.note(session.name, session.purpose, analysis.cold)?.let { why ->
                                stats.record("sessions built|${analyzer.id}|$why", 1)
                            }
                        }
                    }
                    if (flown.plan !== plan) {
                        cache.forget(key)
                    }
                    flown.plan?.let { cache.finish(key(analyzer, target, it), analysis) }
                } finally {
                    flight.complete(analysis)
                }
                val ran = flown.plan
                if (
                    ran != null &&
                    warmUpRuns > 0 &&
                    analysis.verdict.outcome == Outcome.OK &&
                    target.relPath.endsWith(KOTLIN) &&
                    warmed.add(analyzer.id)
                ) {
                    repeat(warmUpRuns) {
                        started.again()
                        attempt(ran.body)
                    }
                }
            } finally {
                started.rest()
                attempt(ended)
                unfinished -= started
                started.end()
            }
        }
        return flight
    }

    private class Flown(
        val analysis: Analysis,
        val plan: Plan.Run?
    )

    private fun current(analyzer: Analyzer, target: Target, plan: Plan.Run, holder: String?, started: Started): Flown {
        val began = now()
        var flown = Flown(analyze(analyzer, target, plan), plan)
        var again = 0
        while (flown.analysis.verdict.outrun && again < REPLANS) {
            again++
            attempt { stats.record("plans outrun|${analyzer.id}", 1) }
            started.again()
            flown =
                when (val next = planned(analyzer, target, holder)) {
                    Plan.NotApplicable -> return flown
                    is Plan.Skip -> Flown(Analysis(skipped(next), Duration.ZERO, false), null)
                    is Plan.Run -> Flown(analyze(analyzer, target, next), next)
                }
        }
        return if (again == 0) flown else Flown(Analysis(flown.analysis.verdict, now() - began, false), flown.plan)
    }

    private fun analyze(analyzer: Analyzer, target: Target, plan: Plan.Run): Analysis {
        val started = now()
        val verdict =
            try {
                plan.body()
            } catch (failure: Throwable) {
                attempt { onError("${analyzer.id} on ${target.relPath}", failure) }
                Verdict(Outcome.FAILED, emptyList(), failure.toString().take(NOTE_LENGTH))
            }
        return Analysis(verdict, now() - started, false)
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

internal const val REPLANS = 3
