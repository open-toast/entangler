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

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Deadlines
import com.toasttab.entangler.Quiet
import com.toasttab.entangler.Roster
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.workspace.Survey
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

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
    var current: Snapshot? = null
    var edited = false

    var unanalyzed: String? = null

    var unfinished: String? = null

    var spared: String? = null

    var lacking: List<Unbuilt> = emptyList()

    var owner: String? = null

    val delivered = mutableSetOf<String>()

    var retry: Retry? = null

    var queued = false

    var needed = false

    var upkeep: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

    fun outstanding(): List<CompletableFuture<*>> =
        if (upkeep.isDone) listOfNotNull(baseline, current).flatMap { it.analyses.values }.filter { !it.isDone } else listOf(upkeep)
}

internal class Checkout(
    val worktree: Worktree,
    val entered: Instant
) {
    var commit: String? = null

    val seen = mutableMapOf<String, FileTime>()

    var survey: CompletableFuture<Survey?>? = null

    var taken: CompletableFuture<Unit>? = null

    var looked = false

    var lookStarted: Duration = Duration.ZERO

    var rewritten = false

    var commander: String? = null

    var commandEnded: Duration? = null
}

internal class Shells {
    private class Span(
        val start: Instant,
        var end: Instant?
    )

    private val spans = ArrayDeque<Span>()
    private var open = 0

    @Synchronized
    fun began(at: Instant) {
        if (open == 0) {
            spans += Span(at, null)
            if (spans.size > MAX_SPANS) {
                val first = spans.removeFirst()
                val second = spans.removeFirst()
                spans.addFirst(Span(first.start, second.end))
            }
        }
        open++
    }

    @Synchronized
    fun ended(at: Instant) {
        open = maxOf(open - 1, 0)
        if (open == 0) {
            spans.lastOrNull()?.end = at
        }
    }

    @Synchronized
    fun rested(at: Instant) {
        if (open > 0) {
            open = 0
            spans.lastOrNull()?.end = at
        }
    }

    @Synchronized
    fun covers(at: Instant): Boolean =
        spans.any { it.start <= at && it.end?.let { end -> at <= end } != false }
}

internal class Session(
    val id: String
) {
    /**
     * Hold this lock while reading or changing session state, but release it before waiting so other agents in the session
     * can handle events.
     */
    val turn = ReentrantLock()

    /** Hold [turn] exactly once before calling. A single unlock would leave a reentrant caller holding the lock during [block]. */
    inline fun <T> away(block: () -> T): T {
        turn.unlock()
        try {
            return block()
        } finally {
            turn.lock()
        }
    }

    @Volatile
    var heard: Duration = Duration.ZERO

    var resting = false

    val files = mutableMapOf<Path, FileState>()

    @Volatile
    var lastEvent: Instant = Instant.EPOCH

    val reviewed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    val checkouts = mutableMapOf<Path, Checkout>()

    val shells = ConcurrentHashMap<Path, Shells>()

    val own = ConcurrentHashMap<Path, Shells>()

    val running = mutableSetOf<String>()

    var left: List<Told> = emptyList()

    var greeted = false

    val unconfigured = mutableSetOf<String>()

    var awaiting = false

    val unchecked = mutableSetOf<String>()

    val untoldUnchecked = linkedMapOf<String, Pair<String, Unchecked>>()

    var awaited: Set<Any> = emptySet()

    fun rest() {
        resting = true
        files.values.removeIf { !it.edited }
        for (state in files.values) {
            state.baseline = null
            state.baselineKnown = false
            state.current = null
            state.spared = null
            state.unanalyzed = null
            state.unfinished = null
        }
        for (checkout in checkouts.values) {
            checkout.survey = null
            checkout.looked = false
        }
    }
}

internal class Sessions(
    kept: Duration,
    private val idle: Duration,
    private val now: () -> Duration,
    private val clock: InstantSource,
    private val deadlines: Deadlines,
    private val release: (String) -> Int
) {
    private val editors = ConcurrentHashMap<Path, Session>()
    private val holders = ConcurrentHashMap<Path, Session>()
    private val quiets = ConcurrentHashMap<String, Quiet>()
    private val sessions =
        Caffeine
            .newBuilder()
            .expireAfterAccess(kept)
            .ticker { now().toNanos() }
            .executor(Runnable::run)
            .removalListener<String, Session> { id, session, _ ->
                editors.values.removeIf { it === session }
                holders.values.removeIf { it === session }
                quiets.remove(id)?.cancel()
            }
            .build<String, Session>()
    private val rests = AtomicInteger()
    private val closed = AtomicInteger()

    val size: Int
        get() {
            sessions.cleanUp()
            return sessions.estimatedSize().toInt()
        }

    val resting: Int
        get() = sessions.asMap().values.count { it.resting }

    val rested: Pair<Int, Int>
        get() = rests.get() to closed.get()

    fun known(id: String): Session? =
        sessions.getIfPresent(id)

    fun get(id: String): Session =
        sessions.get(id) { Session(id) }.also { session ->
            session.lastEvent = clock.instant()
            session.heard = now()
            quiets.computeIfAbsent(id) { Quiet(deadlines, idle, now) { idled(session) } }.touch()
        }

    private fun idled(session: Session) {
        if (session.turn.isLocked) {
            quiets[session.id]?.touch()
        } else {
            rest()
        }
    }

    fun rest(): Int {
        val quiet = now() - idle
        var rested = 0
        for (session in sessions.asMap().values) {
            if (session.resting || session.heard > quiet || !session.turn.tryLock()) {
                continue
            }
            try {
                if (session.heard <= quiet) {
                    session.rest()
                    closed.addAndGet(release(session.id))
                    rested++
                }
            } finally {
                session.turn.unlock()
            }
        }
        rests.addAndGet(rested)
        return rested
    }

    fun edits(session: Session, file: Path) {
        editors[file] = session
        holders[file] = session
    }

    fun takes(session: Session, root: Path, file: Path, written: Instant?): Boolean {
        if (editedByAnother(session, file)) {
            return false
        }
        val ran = if (written == null) emptyList() else sessions.asMap().values.filter { it.shells[root]?.covers(written) == true }
        val others = ran.filter { it !== session }
        val holder =
            when {
                ran.isEmpty() || (others.isNotEmpty() && others.size < ran.size) -> holder(file) ?: session
                others.isEmpty() -> session
                else -> others.first()
            }
        holders[file] = holder
        return holder === session
    }

    fun heldByAnother(session: Session, file: Path): Boolean =
        editedByAnother(session, file) || holder(file)?.let { it !== session } == true

    private fun holder(file: Path): Session? {
        val holder = holders[file] ?: return null
        if (holder.lastEvent < clock.instant() - EDITOR_QUIET) {
            holders.remove(file, holder)
            return null
        }
        return holder
    }

    fun editedByAnother(session: Session, file: Path): Boolean {
        val editor = editors[file] ?: return false
        if (editor === session) {
            return false
        }
        if (editor.lastEvent < clock.instant() - EDITOR_QUIET) {
            editors.remove(file, editor)
            return false
        }
        return true
    }

    fun active(span: Duration): Int {
        val since = clock.instant() - span
        return sessions.asMap().values.count { it.lastEvent >= since }
    }
}

internal fun <T : Any> await(future: CompletableFuture<out T?>, deadline: Duration): T? {
    val remaining = deadline - monotonic()
    return runCatching { if (remaining.isPositive) future.get(remaining.toNanos(), TimeUnit.NANOSECONDS) else future.getNow(null) }
        .getOrNull()
}

internal fun signature(finding: Finding, lines: List<String>): String =
    "${finding.analyzer}|${finding.rule}|${finding.message}|${lines.getOrNull(finding.line - 1)?.trim().orEmpty()}"

/**
 * Keep [by] even though the signature includes an analyzer name. Compiler errors are reported under a different name,
 * and only the analyzer that produced them can confirm they are gone.
 */
internal fun keys(by: String, findings: List<Finding>, lines: List<String>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return findings.map { finding ->
        val base = "$by|${signature(finding, lines)}"
        "$base#${seen.merge(base, 1, Int::plus)}"
    }
}

internal fun introduced(current: List<Finding>, currentText: String, baseline: List<Finding>, baselineText: String?): List<Finding> {
    val accounted = mutableMapOf<String, Int>()
    val baselineLines = baselineText?.lines().orEmpty()
    for (finding in baseline) {
        accounted.merge(signature(finding, baselineLines), 1, Int::plus)
    }
    val lines = currentText.lines()
    return current.filter { finding ->
        val key = signature(finding, lines)
        val left = accounted[key] ?: 0
        if (left > 0) {
            accounted[key] = left - 1
        }
        left == 0
    }
}

private val EDITOR_QUIET = Duration.ofMinutes(5)

private const val MAX_SPANS = 64

internal const val SOME_SUBAGENT = "*"
