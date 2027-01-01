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
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.log.LoggedAnalysis
import com.toasttab.entangler.log.LoggedEvent
import com.toasttab.entangler.log.StopSteps
import com.toasttab.entangler.log.TasksAsked
import com.toasttab.entangler.log.ToldFinding
import com.toasttab.entangler.toMicros
import java.time.Duration
import java.time.Instant

internal class Record {
    private val analyses = mutableListOf<LoggedAnalysis>()

    val late = sortedSetOf<String>()

    var pending = 0

    var withheld = 0

    var later = 0

    var unresolved = -1

    var resolved = -1

    var unanalyzed = 0

    var unread = 0

    var replanned = 0

    var passed = 0

    val unfinished = mutableSetOf<FileState>()

    val rewritten = mutableSetOf<FileState>()

    fun waitAgain() {
        pending = 0
        later = 0
        late.clear()
        unfinished.clear()
    }

    var steps: StopSteps? = null

    val released = mutableListOf<String>()

    var tasks: TasksAsked? = null

    val unchecked = mutableListOf<String>()

    var heard = true

    val worktrees = sortedSetOf<String>()

    var unsent = false

    val delivered = mutableListOf<Triple<FileState, Finding, String>>()

    val once = mutableListOf<Pair<Once, String>>()

    val hold = mutableListOf<String>()

    val shown = mutableListOf<Told>()

    val carried = mutableListOf<String>()

    val notices = mutableListOf<String>()

    val analyzed: Boolean
        get() = analyses.isNotEmpty() || pending > 0

    fun note(relPath: String, analyzer: String, analysis: Analysis, retries: Int?) {
        analyses +=
            LoggedAnalysis(
                file = relPath,
                analyzer = analyzer,
                outcome = analysis.verdict.outcome.name,
                micros = analysis.took.toMicros(),
                cached = analysis.cached,
                findings = analysis.verdict.findings.size,
                note = analysis.verdict.note?.lineSequence()?.firstOrNull()?.take(NOTE_KEPT),
                against = analysis.verdict.against,
                retries = retries,
            )
    }

    fun entry(event: Event, at: Instant, took: Duration, fresh: List<Told>, blocked: Boolean): LoggedEvent =
        LoggedEvent(
            at = at.toEpochMilli(),
            session = event.session,
            harness = event.harness.name,
            event = event.moment.label,
            agent = event.agent,
            tool = event.tool,
            worktrees = worktrees.toList().ifEmpty { null },
            micros = took.toMicros(),
            pending = pending,
            withheld = withheld,
            later = later,
            blocked = blocked,
            unresolved = unresolved.takeIf { it >= 0 },
            resolved = resolved.takeIf { unresolved >= 0 },
            unanalyzed = unanalyzed.takeIf { unresolved >= 0 },
            unread = unread.takeIf { unresolved >= 0 },
            replanned = replanned.takeIf { unresolved >= 0 },
            unfinished = passed.takeIf { unresolved >= 0 },
            steps = steps,
            listed = event.listed.ifEmpty { null },
            released = released.toList().ifEmpty { null },
            tasks = tasks,
            unchecked = unchecked.toList().ifEmpty { null },
            heard = heard,
            unsent = unsent.takeIf { it },
            held = event.held.takeIf { event.moment == Moment.STOP || event.moment == Moment.SUBAGENT_STOP },
            carried = carried.toList().ifEmpty { null },
            hold = hold.toList().ifEmpty { null },
            notices = notices.toList().ifEmpty { null },
            analyses = analyses.toList(),
            told = fresh.map { ToldFinding(it.relPath, it.finding.analyzer, it.finding.rule, it.finding.line) },
            shown = shown.map { ToldFinding(it.relPath, it.finding.analyzer, it.finding.rule, it.finding.line) }.ifEmpty { null },
        )
}

private const val NOTE_KEPT = 300

internal const val SAID_FINDINGS = "findings"
internal const val SAID_SYNC = "sync"
internal const val SAID_REBUILDING = "rebuilding"
internal const val SAID_OUTRUN = "outrun"
internal const val SAID_SILENT = "silent"
internal const val SAID_UNANALYZED = "unanalyzed"
internal const val SAID_UNPLACED = "unplaced"
internal const val SAID_UNFINISHED = "unfinished"
internal const val SAID_UNREAD = "unread"
internal const val SAID_UNANSWERED = "unanswered"
internal const val SAID_LOST = "lost"
internal const val SAID_STANDING = "standing"
internal const val SAID_TASKS = "tasks"
internal const val SAID_COMMITTING = "committing"
internal const val SAID_UNCONFIGURED = "unconfigured"
internal const val SAID_UNBUILT = "unbuilt"
internal const val SAID_UNCHECKED = "unchecked"
