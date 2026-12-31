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

import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Outcome

internal enum class Why {
    FAILED,

    SKIPPED,

    EARLIER,

    UNTRACED,
}

internal class Unanalyzed(
    val analyzers: List<String>,
    val said: String,
    val unsettled: Boolean,
    val why: Why,
    val builders: List<String>,
    val outrun: Boolean = false,
    val unanswered: Boolean = false,
)

internal fun Snapshot.unresolved(
    baseline: Snapshot?,
    alone: Boolean,
    unsynced: Boolean,
    resolves: (String) -> Boolean,
    known: Boolean = true,
    shared: Boolean = false,
): Map<String, List<Finding>> {
    val said = if (unsynced) analyses.keys.filterNot(resolves) else analyses.keys
    return said.associateWith { (introduced(it, baseline, AT_ONCE, alone, known, shared) as? Reading.Findings)?.list.orEmpty() }
}

internal fun Snapshot.unplaced(
    baseline: Snapshot?,
    alone: Boolean,
    unsynced: Boolean,
    resolves: (String) -> Boolean,
    known: Boolean = true,
    shared: Boolean = false,
): Map<String, List<Finding>> {
    val said = if (unsynced) analyses.keys.filterNot(resolves) else analyses.keys
    return said
        .associateWith { (introduced(it, baseline, AT_ONCE, alone, known, shared) as? Reading.Findings)?.unplaced.orEmpty() }
        .filterValues { it.isNotEmpty() }
}

internal fun Snapshot.unanalyzed(resolves: (String) -> Boolean, unsynced: () -> Boolean): Unanalyzed? {
    val failed =
        analyses
            .mapNotNull { (analyzer, analysis) ->
                analysis
                    .getNow(null)
                    ?.verdict
                    ?.takeIf { it.outcome != Outcome.OK }
                    ?.let { analyzer to it }
            }
            .filter { (analyzer, _) -> !resolves(analyzer) || !unsynced() }
    return failed.takeIf { it.isNotEmpty() }?.let { found ->
        Unanalyzed(
            found.map { it.first },
            found.first().second.note.orEmpty(),
            found.any { it.second.unsettled },
            if (found.first().second.outcome == Outcome.SKIPPED) Why.SKIPPED else Why.FAILED,
            found.flatMap { it.second.tasks }.distinct(),
            found.any { it.second.outrun },
            found.any { it.second.unanswered },
        )
    }
}

internal fun Snapshot.unmeasured(
    baseline: Snapshot?,
    alone: Boolean,
    resolves: (String) -> Boolean,
    known: Boolean = true,
    shared: Boolean = false,
    unsynced: () -> Boolean,
): Unanalyzed? {
    val withheld =
        analyses.keys.filter { analyzer ->
            (reading(analyzer, AT_ONCE) as? Reading.Findings)?.list?.isNotEmpty() == true &&
                introduced(analyzer, baseline, AT_ONCE, alone, known, shared) is Reading.Unreliable &&
                (!resolves(analyzer) || !unsynced())
        }
    if (withheld.isEmpty()) {
        return null
    }
    if (!known) {
        return Unanalyzed(withheld, "", false, Why.UNTRACED, emptyList())
    }
    val before = baseline?.unanalyzed(resolves) { false }
    return Unanalyzed(
        withheld,
        before?.said.orEmpty(),
        before?.unsettled == true,
        Why.EARLIER,
        before?.builders.orEmpty(),
        before?.outrun == true,
        before?.unanswered == true,
    )
}
