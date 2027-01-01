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

import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CompletableFuture

internal class Retry(
    val content: String,
    val since: Instant
) {
    var tries = 0

    var watch: Path? = null

    var seen: String? = null
}

internal class FileState(
    val worktree: Worktree,
    val relPath: String,
    val holder: String
) {
    var baseline: Snapshot? = null
    var baselineKnown = false

    var untraced = false

    var tracing = false

    var shared = false

    var before: String? = null
    var current: Snapshot? = null
    var edited = false

    private val marks = mutableMapOf<Mark, String?>()

    fun at(kind: Mark): String? =
        marks[kind]

    fun marked(kind: Mark): Boolean =
        marks[kind] == current?.content

    fun mark(kind: Mark) {
        marks[kind] = current?.content
    }

    fun unmark() {
        marks.clear()
        late = emptySet()
        slow = false
        stalled = null
    }

    private var late: Set<CompletableFuture<Analysis>> = emptySet()

    private var slow = false

    private var stalled: CompletableFuture<Unit>? = null

    private fun pending(): Set<CompletableFuture<Analysis>>? =
        listOfNotNull(baseline, current)
            .takeIf { upkeep.isDone && it.all(Snapshot::planned) }
            ?.flatMapTo(mutableSetOf()) { snapshot -> snapshot.analyses.values.filter { !it.isDone } }

    fun underWay(): Boolean =
        pending()?.isNotEmpty() != false

    fun unfinished() {
        if (Mark.UNFINISHED !in marks || !marked(Mark.UNFINISHED)) {
            late = emptySet()
            slow = false
        }
        mark(Mark.UNFINISHED)
        val now = pending()
        if (now == null) {
            slow = true
        } else {
            late = late + now
        }
        stalled = upkeep.takeIf { !it.isDone }
    }

    fun unplanned(): Boolean =
        at(Mark.UNFINISHED) != null && marked(Mark.UNFINISHED) && stalled?.isDone == false

    fun passable(): Boolean {
        val now = pending()
        return marked(Mark.UNFINISHED) && (retry?.content == current?.content || if (now == null) slow else late.containsAll(now))
    }

    var lacking: List<Unbuilt> = emptyList()

    val unplaced = mutableSetOf<String>()

    class Noted(
        val marks: Map<Mark, String?>,
        val late: Set<CompletableFuture<Analysis>>,
        val slow: Boolean,
        val stalled: CompletableFuture<Unit>?,
        val lacking: List<Unbuilt>,
        val unplaced: Set<String>,
    )

    fun noted(): Noted =
        Noted(marks.toMap(), late, slow, stalled, lacking, unplaced.toSet())

    fun renote(noted: Noted) {
        marks.clear()
        marks += noted.marks
        late = noted.late
        slow = noted.slow
        stalled = noted.stalled
        lacking = noted.lacking
        unplaced.clear()
        unplaced += noted.unplaced
    }

    var owner: String? = null

    var left: String? = null

    val delivered = mutableSetOf<String>()

    var retry: Retry? = null

    var queued = false

    var written: Set<String>? = null

    var needed = false

    var upkeep: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

    fun outstanding(): List<CompletableFuture<*>> =
        if (upkeep.isDone) listOfNotNull(baseline, current).flatMap { it.analyses.values }.filter { !it.isDone } else listOf(upkeep)
}

internal const val SOME_SUBAGENT = "*"
