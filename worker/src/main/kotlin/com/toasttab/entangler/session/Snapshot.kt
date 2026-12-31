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
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.monotonic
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
        val list: List<Finding>
    ) : Reading
}

internal class Snapshot(
    val content: String,
    wiring: Wiring,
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

    fun stands(wired: Wiring) {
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
                mine === theirs ||
                    (now != null && then != null && now.outcome == then.outcome && now.findings == then.findings && now.errors == then.errors)
            }

    fun reading(analyzer: String, deadline: Duration): Reading {
        val said = (await(analyses[analyzer] ?: return Reading.Unreliable(0), deadline) ?: return Reading.Pending).verdict
        val grounded = grounded(analyzer, deadline) ?: return Reading.Pending
        return if (said.outcome == Outcome.OK && grounded) Reading.Findings(said.findings) else Reading.Unreliable(said.findings.size)
    }

    fun grounded(analyzer: String, deadline: Duration): Boolean? =
        roster
            .under(analyzer)
            .mapNotNull { (ground, by) -> analyses[by]?.let { ground to (await(it, deadline) ?: return null).verdict.outcome } }
            .all { (ground, outcome) -> ground.holds(outcome) }

    fun introduced(analyzer: String, baseline: Snapshot?, deadline: Duration, alone: Boolean): Reading {
        val now = reading(analyzer, deadline)
        if (roster.establishes(analyzer, Ground.COMPILES) && now is Reading.Unreliable) {
            return uncompiled(analyzer, baseline, deadline) ?: now
        }
        if (now !is Reading.Findings || (!alone && roster.compiles(analyzer))) {
            return now
        }
        return when (val before = baseline?.reading(analyzer, deadline) ?: Reading.Findings(emptyList())) {
            Reading.Pending -> before
            is Reading.Unreliable -> Reading.Unreliable(now.list.size)
            is Reading.Findings -> Reading.Findings(introduced(now.list, content, before.list, baseline?.content))
        }
    }
}

private fun Snapshot.uncompiled(analyzer: String, baseline: Snapshot?, deadline: Duration): Reading? {
    val errors = analyses[analyzer]?.getNow(null)?.verdict?.errors.orEmpty()
    if (errors.isEmpty()) {
        return null
    }
    if (!(grounded(analyzer, deadline) ?: return Reading.Pending)) {
        return null
    }
    val before = baseline?.let { await(it.analyses[analyzer] ?: return null, deadline) ?: return Reading.Pending }
    return if (baseline == null || before?.verdict?.outcome == Outcome.OK) Reading.Findings(errors) else null
}

internal fun <T : Any> await(future: CompletableFuture<out T?>, deadline: Duration): T? {
    val remaining = deadline - monotonic()
    return runCatching { if (remaining.isPositive) future.get(remaining.toNanos(), TimeUnit.NANOSECONDS) else future.getNow(null) }
        .getOrNull()
}
