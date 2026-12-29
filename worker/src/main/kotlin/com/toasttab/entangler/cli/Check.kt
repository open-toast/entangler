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
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.log.CheckTimings
import com.toasttab.entangler.log.TimedAnalysis
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.toMicros
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import java.nio.file.Path
import java.time.Duration
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText

internal class Check(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val scheduler: Scheduler,
) {
    fun print(paths: List<Path>): String {
        val tally = Tally()
        val printed = paths.joinToString("") { print(it, tally) }
        return printed + tally.line()
    }

    private fun print(path: Path, tally: Tally): String {
        if (!path.exists()) {
            return tally.unchecked("$path: no such file\n")
        }
        if (!path.isDirectory()) {
            return analyze(path, tally)
        }
        val changed = worktrees.changedUnder(path) ?: return tally.unchecked(outside(path))
        val gap = changed.gap?.let { tally.unchecked("$path: $it\n") }.orEmpty()
        if (changed.files.isEmpty()) {
            return gap.ifEmpty { "$path: the branch changes no source file here\n" }
        }
        return gap + changed.files.joinToString("") { analyze(it, tally) }
    }

    private fun analyze(file: Path, tally: Tally): String {
        if (!tally.seen.add(file)) {
            return ""
        }
        val (worktree, relPath) = worktrees.find(file) ?: return tally.unchecked(outside(file))
        val content = runCatching { file.readText() }.getOrElse { return tally.unchecked("$file: unreadable\n") }
        wirings.need(worktree, relPath)
        wirings.settle(worktree, relPath, LIMIT)
        val analyses =
            scheduler.submit(Target(worktree, relPath, content)).map { (analyzer, future) ->
                analyzer to
                    future.get(LIMIT.toMinutes(), TimeUnit.MINUTES)
            }
        val stale = wirings.outdated(worktree, relPath).firstOrNull()?.second?.takeIf { analyses.isNotEmpty() }
        tally.files++
        tally.findings += analyses.sumOf { it.second.verdict.findings.size }
        if (stale != null || analyses.any { it.second.verdict.outcome != Outcome.OK }) {
            tally.unanalyzed++
        }
        return buildString {
            append(relPath).append('\n')
            if (stale != null) {
                append("  not synced: $stale, so the analyzers read the build as it was\n")
            }
            for ((analyzer, analysis) in analyses) {
                val verdict = analysis.verdict
                val source = if (analysis.cached) "cached" else "%.1f ms".format(Locale.ROOT, analysis.took.toMicros() / MICROS_PER_MILLI)
                append("  %-10s %-9s %-9s %s\n".format(analyzer, verdict.outcome, source, verdict.note.orEmpty()))
                verdict.findings.forEach { append("    ${it.line}:${it.column} ${it.rule}: ${it.message.take(240)}\n") }
            }
        }
    }

    fun timings(path: String, content: String): String {
        val (worktree, relPath) =
            worktrees.find(Path.of(path))
                ?: return CheckTimings(error = outside(Path.of(path)).trim()).print()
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

private val LIMIT = Duration.ofMinutes(5)

private class Tally {
    val seen = mutableSetOf<Path>()
    var files = 0
    var findings = 0
    var unanalyzed = 0
    private var unchecked = 0

    fun unchecked(said: String): String {
        unchecked++
        return said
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
                "${counted(unchecked, "path")} not checked".takeIf { unchecked > 0 },
            )
        return ending("check", ending, counts)
    }
}
