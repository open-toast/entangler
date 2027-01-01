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

package com.toasttab.entangler.cli

import com.toasttab.entangler.MICROS_PER_MILLI
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.log.CheckTimings
import com.toasttab.entangler.log.TimedAnalysis
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.toMicros
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.isSource
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

internal class Check(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val scheduler: Scheduler,
    private val clock: InstantSource,
    private val pause: (Duration) -> Unit,
) {
    fun print(paths: List<Path>): String {
        val tally = Tally()
        val printed = paths.joinToString("") { print(it, tally) }
        return printed + tally.line()
    }

    private fun synced(worktree: Worktree, relPath: String) {
        wirings.need(worktree, relPath)
        wirings.settle(worktree, relPath, LIMIT)
    }

    private fun print(path: Path, tally: Tally): String {
        if (!path.isAbsolute) {
            return tally.unchecked(unplaced(path))
        }
        if (!path.exists()) {
            return tally.unchecked("$path: no such file\n")
        }
        if (!path.isDirectory()) {
            return analyze(path, tally, named = true).orEmpty()
        }
        val changed = worktrees.changedUnder(path) ?: return tally.unchecked(outside(path))
        val gap = changed.gap?.let { tally.unlisted("$path: $it\n") }.orEmpty()
        val covered = changed.files.mapNotNull { analyze(it, tally, named = false) }
        if (covered.isEmpty()) {
            return gap.ifEmpty { "$path: the branch changes no file here that an analyzer covers\n" }
        }
        return gap + covered.joinToString("")
    }

    private fun analyze(file: Path, tally: Tally, named: Boolean): String? {
        if (!tally.seen.add(file)) {
            return ""
        }
        val found = worktrees.find(file)
        val content = found?.let { readChanged(file, it.second, named) }
        if (found == null || content == null) {
            return if (named) tally.unchecked(if (found == null) outside(file) else "$file: unreadable\n") else null
        }
        val (worktree, relPath) = found
        if (named || isSource(relPath) || wirings.outdated(worktree, relPath).isNotEmpty()) {
            synced(worktree, relPath)
        }
        val analyses = settled(Target(worktree, relPath, content))
        if (!named && analyses.isEmpty()) {
            return null
        }
        val stale = wirings.outdated(worktree, relPath).firstOrNull()?.second?.takeIf { analyses.isNotEmpty() }
        val verdicts = analyses.map { it.second.verdict }
        tally.files++
        tally.findings += verdicts.sumOf { it.findings.size }
        tally.errors += verdicts.sumOf { it.compiler.size }
        if (stale != null || verdicts.any { it.outcome != Outcome.OK }) {
            tally.unanalyzed++
        }
        tally.tasks += verdicts.flatMap { verdict -> verdict.tasks + verdict.unbuilt.mapNotNull { it.builder } }
        tally.rebuilt = tally.rebuilt || verdicts.any { it.unsettled && !it.outrun && !it.unanswered }
        tally.unanswered = tally.unanswered || verdicts.any { it.unanswered }
        tally.outrun = tally.outrun || verdicts.any { it.outrun }
        tally.unsynced = tally.unsynced || stale != null || verdicts.any { it.sync }
        return buildString {
            append(relPath).append('\n')
            if (stale != null) {
                append("  not synced: $stale, so the analyzers read the build as it was\n")
            }
            for ((analyzer, analysis) in analyses) {
                val verdict = analysis.verdict
                val source = if (analysis.cached) "cached" else "%.1f ms".format(Locale.ROOT, analysis.took.toMicros() / MICROS_PER_MILLI)
                val doubt = verdict.doubt?.let { " A build may not report these errors: $it." }.orEmpty()
                append("  %-10s %-9s %-9s %s\n".format(analyzer, verdict.outcome, source, verdict.note.orEmpty() + doubt))
                (verdict.findings + verdict.compiler).forEach { append("    ${it.line}:${it.column} ${it.rule}: ${it.message.take(240)}\n") }
            }
        }
    }

    private fun settled(target: Target): List<Pair<String, Analysis>> {
        val first = analyzed(target)
        val settles = first.mapNotNull { it.second.verdict.settles }.maxOrNull() ?: return first
        pause(Duration.between(clock.instant(), settles).coerceIn(Duration.ZERO, SETTLE))
        return analyzed(target)
    }

    private fun analyzed(target: Target): List<Pair<String, Analysis>> =
        scheduler.submit(target).map { (analyzer, future) -> analyzer to future.get(LIMIT.toMinutes(), TimeUnit.MINUTES) }

    fun timings(path: String, content: String): String {
        val file = Path.of(path)
        if (!file.isAbsolute) {
            return CheckTimings(error = unplaced(file).trim()).print()
        }
        val (worktree, relPath) = worktrees.find(file) ?: return CheckTimings(error = outside(file).trim()).print()
        val start = monotonic()
        val analyses = scheduler.submit(Target(worktree, relPath, content))
        val finished = ConcurrentHashMap<String, Duration>()
        analyses.forEach { (analyzer, future) -> future.whenComplete { _, _ -> finished[analyzer] = monotonic() } }
        val timed =
            analyses.map { (analyzer, future) ->
                val analysis = future.get(LIMIT.toMinutes(), TimeUnit.MINUTES)
                TimedAnalysis(
                    analyzer = analyzer,
                    outcome = analysis.verdict.outcome.name,
                    cached = analysis.cached,
                    runMicros = analysis.took.toMicros(),
                    totalMicros = ((finished[analyzer] ?: monotonic()) - start).toMicros(),
                    note = analysis.verdict.note,
                    found = analysis.verdict.findings.map { "${it.line}:${it.column} ${it.rule} ${it.message}" },
                )
            }
        return CheckTimings(timed).print()
    }
}

internal val LIMIT: Duration = Duration.ofMinutes(5)

private val SETTLE = Duration.ofSeconds(2)

private class Tally {
    val seen = mutableSetOf<Path>()
    var files = 0
    var findings = 0
    var unanalyzed = 0

    var errors = 0

    val tasks = linkedSetOf<String>()

    var unsynced = false

    var rebuilt = false

    var outrun = false

    var unanswered = false
    private var unchecked = 0

    private var unlisted = false

    fun unchecked(said: String): String {
        unchecked++
        return said
    }

    fun unlisted(said: String): String {
        unlisted = true
        return unchecked(said)
    }

    fun line(): String {
        val ending =
            when {
                unchecked > 0 -> Ending.FAILED
                findings > 0 -> Ending.FOUND
                unanalyzed > 0 -> Ending.INCOMPLETE
                else -> Ending.PASSED
            }
        val counts =
            listOfNotNull(
                counted(files, "file"),
                counted(findings, "finding"),
                "${counted(unanalyzed, "file")} not analyzed",
                counted(errors, "compiler error").takeIf { errors > 0 },
                "${counted(unchecked, "path")} not checked".takeIf { unchecked > 0 },
            )
        return ending("check", ending, counts, next().takeIf { ending == Ending.INCOMPLETE || ending == Ending.FAILED }.orEmpty())
    }

    private fun next(): List<String> {
        val shown = tasks.take(MAX_TASKS).joinToString(", ") + if (tasks.size > MAX_TASKS) " and ${tasks.size - MAX_TASKS} more" else ""
        return listOfNotNull(
            "name paths that exist in a checkout".takeIf { unchecked > 0 && !unlisted },
            "name the files to check".takeIf { unlisted },
            "run $shown with Gradle".takeIf { tasks.isNotEmpty() },
            "run entangle sync".takeIf { unsynced },
            "let the build that is running end".takeIf { rebuilt },
            "wait until the files it names are no longer being written".takeIf { outrun },
            "see that git answers in the checkout".takeIf { unanswered },
        )
    }
}

private const val MAX_TASKS = 4
