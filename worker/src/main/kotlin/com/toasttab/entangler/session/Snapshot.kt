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

package com.toasttab.entangler.session

import com.toasttab.entangler.Roster
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.workspace.Wiring
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal sealed interface Reading {
    data object Pending : Reading

    class Unreliable(
        val withheld: Int
    ) : Reading

    class Findings(
        val list: List<Finding>,
        val unplaced: List<Finding> = emptyList(),
        val doubt: String? = null,
    ) : Reading
}

internal class Snapshot(
    val content: String,
    wiring: Wiring?,
    analyses: Map<String, CompletableFuture<Analysis>>?,
    private val roster: Roster,
) {
    var wiring = wiring
        private set

    var analyses: Map<String, CompletableFuture<Analysis>> = analyses.orEmpty()
        private set

    var planned = analyses != null
        private set

    fun plan(started: Map<String, CompletableFuture<Analysis>>) {
        analyses = started
        planned = true
    }

    fun stands(wired: Wiring?) {
        wiring = wired
    }

    val folded = mutableSetOf<String>()

    val untold = mutableListOf<Pair<Finding, String>>()

    fun agrees(other: Snapshot): Boolean =
        analyses.keys == other.analyses.keys &&
            analyses.all { (analyzer, mine) ->
                val theirs = other.analyses.getValue(analyzer)
                val now = mine.getNow(null)?.verdict
                val then = theirs.getNow(null)?.verdict
                mine === theirs || (now != null && then != null && now.says(then))
            }

    fun reading(analyzer: String, wait: Wait): Reading {
        val said = (wait(analyses[analyzer] ?: return Reading.Unreliable(0)) ?: return Reading.Pending).verdict
        val unmet = under(analyzer, wait)?.filter { (ground, verdict) -> !ground.holds(verdict.outcome) } ?: return Reading.Pending
        val unresolved = unmet.all { (ground, verdict) -> ground == Ground.COMPILES && verdict.unresolved() }
        return if (said.outcome == Outcome.OK && unresolved) {
            Reading.Findings(said.findings, doubt = unmet.firstOrNull()?.second?.note)
        } else {
            Reading.Unreliable(said.findings.size)
        }
    }

    fun grounded(analyzer: String, wait: Wait): Boolean? =
        under(analyzer, wait)?.all { (ground, verdict) -> ground.holds(verdict.outcome) }

    private fun under(analyzer: String, wait: Wait): List<Pair<Ground, Verdict>>? =
        roster
            .under(analyzer)
            .mapNotNull { (ground, by) -> analyses[by]?.let { ground to (wait(it) ?: return null).verdict } }

    /**
     * Type resolution uses the current contents of other files even for [baseline]. Unless this file is [alone] among the
     * edits, a finding in both versions may have come from another edit.
     */
    fun introduced(analyzer: String, baseline: Snapshot?, wait: Wait, alone: Boolean, known: Boolean = true, shared: Boolean = false): Reading {
        val now = reading(analyzer, wait)
        if (roster.establishes(analyzer, Ground.COMPILES) && now is Reading.Unreliable) {
            return uncompiled(analyzer, baseline, wait).takeIf { known && !shared } ?: now
        }
        val whole = analyses[analyzer]?.let(AT_ONCE)?.verdict?.whole == true
        if (now !is Reading.Findings || whole) {
            return now
        }
        if (shared) {
            return Reading.Findings(emptyList(), now.list, now.doubt)
        }
        if (!known) {
            return Reading.Unreliable(now.list.size)
        }
        val beside = !alone && roster.compiles(analyzer)
        return when (val before = baseline?.reading(analyzer, wait) ?: Reading.Findings(emptyList())) {
            Reading.Pending -> before

            is Reading.Unreliable -> if (beside) Reading.Findings(emptyList(), now.list, now.doubt) else Reading.Unreliable(now.list.size)

            is Reading.Findings -> {
                val (fresh, accounted) = placed(now.list, content, before.list, baseline?.content)
                Reading.Findings(fresh, if (beside) accounted else emptyList(), now.doubt)
            }
        }
    }
}

private fun Verdict.unresolved(): Boolean =
    outcome == Outcome.DEGRADED &&
        !unsettled &&
        unbuilt.none { it.behind != null } &&
        (compiler.isNotEmpty() || errors.isNotEmpty() || unbuilt.isNotEmpty())

private fun Verdict.says(other: Verdict): Boolean =
    outcome == other.outcome &&
        findings == other.findings &&
        errors == other.errors &&
        compiler == other.compiler &&
        note == other.note &&
        doubt == other.doubt &&
        unsettled == other.unsettled &&
        unbuilt == other.unbuilt &&
        unchecked == other.unchecked &&
        tasks == other.tasks &&
        sync == other.sync &&
        whole == other.whole

private fun Snapshot.uncompiled(analyzer: String, baseline: Snapshot?, wait: Wait): Reading? {
    val errors = analyses[analyzer]?.getNow(null)?.verdict?.errors.orEmpty()
    if (errors.isEmpty()) {
        return null
    }
    if (!(grounded(analyzer, wait) ?: return Reading.Pending)) {
        return null
    }
    val before = baseline?.let { wait(it.analyses[analyzer] ?: return null) ?: return Reading.Pending }
    return if (baseline == null || before?.verdict?.outcome == Outcome.OK) Reading.Findings(errors) else null
}

internal typealias Wait = (CompletableFuture<Analysis>) -> Analysis?

internal val AT_ONCE: Wait = { analysis -> runCatching { analysis.getNow(null) }.getOrNull() }

internal fun <T : Any> await(future: CompletableFuture<out T?>, deadline: Duration, now: () -> Duration): T? {
    val remaining = deadline - now()
    return runCatching { if (remaining.isPositive) future.get(remaining.toNanos(), TimeUnit.NANOSECONDS) else future.getNow(null) }
        .getOrNull()
}
