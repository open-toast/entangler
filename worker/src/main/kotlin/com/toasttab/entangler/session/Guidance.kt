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

import com.toasttab.entangler.Deadlines
import com.toasttab.entangler.Journal
import com.toasttab.entangler.Mode
import com.toasttab.entangler.Roster
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Span
import com.toasttab.entangler.Stats
import com.toasttab.entangler.analyzer.api.COMPILER
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.analyzer.api.sourcesOf
import com.toasttab.entangler.analyzer.api.unsynced
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.log.StopSteps
import com.toasttab.entangler.toMicros
import com.toasttab.entangler.workspace.Looking
import com.toasttab.entangler.workspace.Survey
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.gitDirectory
import com.toasttab.entangler.workspace.operationUnderWay
import com.toasttab.entangler.workspace.readSource
import com.toasttab.entangler.workspace.rewriting
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.withLock
import kotlin.io.path.isDirectory
import kotlin.io.path.notExists

internal class Guidance(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val scheduler: Scheduler,
    private val roster: Roster,
    private val sessions: Sessions,
    private val log: Journal,
    private val settings: Settings,
    private val stats: Stats,
    launcher: Path,
    private val heardWithin: Duration,
    private val clock: InstantSource,
    private val stamps: InstantSource,
    private val read: Looking,
    private val steady: () -> Duration,
    private val deadlines: Deadlines,
    private val failed: (String, Throwable) -> Unit,
) {
    private val wording = Wording(launcher)
    private val ownership = Ownership(sessions.claims)
    private val gradle = GradleAdvice(worktrees, wirings, scheduler, roster, settings, stats, wording, read)
    private val background = Executors.newVirtualThreadPerTaskExecutor()
    private val planning = Semaphore(PLANS_AT_ONCE * settings.agentLimit)
    private val pending = ConcurrentHashMap.newKeySet<CompletableFuture<Unit>>()
    private val batches = ConcurrentHashMap<Session, Batch>()

    private val sighted = ConcurrentHashMap<FileState, Sighting>()

    private val settling = ConcurrentHashMap.newKeySet<FileState>()
    private val armed = AtomicBoolean()

    fun handle(event: Event): Answer {
        if (settings.mode() == Mode.OFF) {
            return Answer()
        }
        val session = sessions.get(event.session)
        session.handling.incrementAndGet()
        try {
            return answer(session, event)
        } finally {
            session.handling.decrementAndGet()
        }
    }

    private fun answer(session: Session, event: Event): Answer {
        val arrived = steady()
        val at = stamps.instant()
        session.turn.withLock {
            val started = steady()
            val heard = started - arrived < heardWithin && (event.moment != Moment.BEFORE_TOOL || event.harness.hearsBeforeTools)
            val record = Record()
            record.heard = heard
            val fresh = mutableListOf<Told>()
            var blocked: String? = null
            var advice: Pair<String, String>? = null
            var committing: String? = null
            if (session.resting) {
                wake(session)
            }
            val actor = event.agent
            val before = Before(actor)
            val concerned = enter(session, event)
            val claimed = scope(session, event, concerned)
            val named = (event.edited + listOfNotNull(event.read)).mapNotNull { worktrees.find(it)?.first }
            val roots = (concerned.map { it.worktree } + named).map { it.root }
            val near = { ownership.mine(session, actor).filter { it.worktree.root in roots } }
            if (event.moment !in ENDS) {
                recheck(session, concerned.map { it.worktree }) { session.files.values.filter { it.worktree.root in roots } }
            }
            revisit(session)
            if (actor != null && event.moment != Moment.SUBAGENT_STOP) {
                ownership.working(session, actor)
            }
            when (event.moment) {
                Moment.SESSION_START -> advice = greet(session, concerned)?.let { SAID_STANDING to it }

                Moment.BEFORE_TOOL -> {
                    before(session, event)
                    if (event.command != null) {
                        found(session, concerned)
                        ownership.began(session, concerned, claimed, actor, at)
                    }
                    if (event.command != null && heard) {
                        val deadline = steady() + settings.editWait
                        fold(session, concerned, deadline)
                        val found = gather(session, deadline, record, { ownership.mine(session, actor) }, near)
                        val advised = session.away { gradle.advise(session, event) }
                        record.once += advised?.told.orEmpty().map { Once.REVIEWED to "${it.relPath}|${it.finding}" }
                        record.tasks = advised?.record
                        advice = advised?.note?.let { SAID_TASKS to it }
                        fresh += found.filterNot { it in advised?.told.orEmpty() }
                        val committed = roots.filter { session.scopes.holds(actor, it) }
                        committing = event.command?.takeIf(::commits)?.let { uncommitted(session, committed, event) }
                    }
                }

                Moment.AFTER_TOOL -> {
                    fold(session, concerned, steady())
                    val edited = after(session, event)
                    if (heard) {
                        val wait = if (edited) settings.editWait else Duration.ZERO
                        fresh += gather(session, steady() + wait, record, { ownership.mine(session, actor) }, near)
                    }
                    if (edited && record.analyzed) {
                        stats.record(
                            if (record.late.isEmpty()) "edit replies|complete" else "edit replies|late|${record.late.joinToString("+")}",
                            1
                        )
                    }
                    if (event.edited.isEmpty() && event.read == null) {
                        session.checkouts.values.forEach { it.looked = false }
                    }
                    if (event.command != null) {
                        ownership.ended(session, concerned, claimed, actor, at, steady())
                        claimed.forEach { look(session, it, AFTER_COMMAND) }
                    }
                }

                Moment.PROMPT -> {
                    ownership.rested(session, at)
                    if (heard) {
                        if (!session.told.said(null, Once.STANDING, "")) {
                            advice = greet(session, concerned)?.let { SAID_STANDING to it }
                        }
                        fold(session, concerned, steady())
                        fresh += gather(session, steady(), record, { ownership.mine(session, actor) }, near)
                    }
                }

                Moment.STOP -> {
                    ownership.rested(session, at)
                    event.running?.let { listed ->
                        record.released += session.running - listed
                        record.released.forEach { ownership.release(session, it) }
                        listed.filter { agent -> session.files.values.any { it.left == agent } }.forEach { ownership.working(session, it) }
                    }
                    if (heard) {
                        blocked = stop(session, event, record, fresh, before)
                    }
                }

                Moment.SUBAGENT_STOP ->
                    if (actor != null) {
                        if (heard) {
                            blocked = stop(session, event, record, fresh, before)
                        }
                        if (blocked == null) {
                            ownership.release(session, actor)
                        }
                    }
            }
            val during = heard && event.moment in DURING
            before.take(session)
            val unchecked = if (during) unchecked(session, actor, record) else null
            val carrying = session.carried
            val said = listOfNotNull(advice, committing?.let { SAID_COMMITTING to it })
            val notes = if (blocked == null) notes(session, event, during, said, unchecked, fresh, record) else emptyList()
            record.notices += notes.map { it.first }
            if (advice?.first == SAID_STANDING) {
                record.once += Once.STANDING to ""
            }
            val took = steady() - started
            record.unsent = outlasted(event, steady() - arrived)
            if (record.unsent || !heard) {
                session.carried = session.carried ?: carrying
                before.restore(session, record) { ownership.owns(session, actor, it) }
                record.delivered.forEach { (state, finding, key) ->
                    state.delivered -= key
                    state.current?.untold?.add(finding to key)
                }
                fresh.clear()
            }
            try {
                log.append(record.entry(event, at, took, fresh, blocked != null).line())
            } catch (failure: Exception) {
                failed("writing an event of session ${session.id} to the event log", failure)
            }
            val byAnalyzer = fresh.groupingBy { it.finding.analyzer }.eachCount()
            byAnalyzer.forEach { (analyzer, count) -> stats.record("findings told|$analyzer", count.toLong()) }
            if (blocked != null) {
                return Answer(hold = blocked)
            }
            return Answer(advice = notes.joinToString("\n") { it.second }.takeIf { notes.isNotEmpty() })
        }
    }

    private fun outlasted(event: Event, after: Duration): Boolean =
        event.harness.setup.hooks
            .filter { it.moment == event.moment }
            .minOfOrNull { it.handler.timeout }
            ?.let { after >= Duration.ofSeconds(it.toLong()) } == true

    private fun notes(
        session: Session,
        event: Event,
        during: Boolean,
        advice: List<Pair<String, String>>,
        unchecked: String?,
        fresh: List<Told>,
        record: Record,
    ): List<Pair<String, String>> {
        val actor = event.agent
        val carried = if (during && actor == null) carried(session, event) else emptyList()
        val before =
            listOfNotNull(
                unconfigured(session, actor, record)?.let { SAID_UNCONFIGURED to it },
                if (during) awaiting(session, actor, event)?.let { SAID_SYNC to it } else null,
                if (during) unbuilt(session, actor, event)?.let { SAID_UNBUILT to it } else null,
                if (during && actor == null) others(session, event, record)?.let { SAID_OTHERS to it } else null,
            )
        val moving = if (during) rebuilt(session, actor, event) else emptyList()
        val after =
            listOfNotNull(
                unchecked?.let { SAID_UNCHECKED to it },
                wording.introduced(fresh, record.later).takeIf { fresh.isNotEmpty() }?.let { SAID_FINDINGS to it },
            )
        return advice + carried + before + moving + after
    }

    private fun uncommitted(session: Session, roots: List<Path>, event: Event): String? {
        val unfinished =
            session.files.values
                .filter { it.edited && it.worktree.root in roots && (it.underWay() || syncing(it) != null) }
                .filter { !it.worktree.root.resolve(it.relPath).notExists() }
                .sortedBy { it.relPath }
        if (unfinished.isEmpty()) {
            return null
        }
        return wording.unfinished(
            unfinished.map { it.worktree.root.resolve(it.relPath) },
            unfinished.map { it.worktree.root }.distinct(),
            event.cwd,
            "you commit or push",
        )
    }

    private fun scope(session: Session, event: Event, concerned: List<Checkout>): List<Checkout> {
        val actor = event.agent
        val ran = event.command?.let { command -> event.cwd?.let { worktrees.ran(command, it) } }
        val edited = event.edited.mapNotNull { worktrees.find(it)?.first }
        val sent = listOfNotNull(event.cwd?.let(worktrees::at))
        (sent + ran.orEmpty() + edited).forEach { session.scopes.add(actor, it.root) }
        if (event.command == null || ran != null) {
            return concerned
        }
        return (concerned + session.checkouts.values.filter { session.scopes.holds(actor, it.worktree.root) }).distinct()
    }

    private fun wake(session: Session) {
        session.resting = false
        for (state in session.files.values.filter { it.edited }) {
            baselineLater(session, state, state.before, !state.untraced)
            state.before = null
            refreshLater(session, state)
        }
    }

    private fun others(session: Session, event: Event, record: Record): String? {
        val theirs =
            ownership
                .others(session) { state ->
                    session.scopes.holds(null, state.worktree.root) &&
                        unresolved(state, alone(session, state)).values.any { it.isNotEmpty() }
                }
                .filterKeys { session.told.first(null, Once.OTHERS, it) }
        record.once += theirs.keys.map { Once.OTHERS to it }
        val told = { agent: String, states: List<FileState> ->
            wording.others(agent.takeIf { it != SOME_SUBAGENT }, states.map { it.worktree.root.resolve(it.relPath) }, event.cwd)
        }
        return theirs.map { (agent, states) -> told(agent, states) }.joinToString("").takeIf { it.isNotEmpty() }
    }

    private fun unconfigured(session: Session, actor: String?, record: Record): String? {
        val said = ownership.mine(session, actor).firstNotNullOfOrNull { wirings.failure(it.worktree, it.relPath) } ?: return null
        if (!session.told.first(actor, Once.UNCONFIGURED, said)) {
            return null
        }
        record.once += Once.UNCONFIGURED to said
        return wording.unconfigured(said)
    }

    /**
     * The snapshot must be [taken][take] after the event finishes waiting. Hold the session lock from then until the reply
     * is decided, or rolling back an unread reply can undo another event's notifications.
     */
    private class Before(
        private val actor: String?,
    ) {
        private var noted: Map<FileState, FileState.Noted>? = null
        private var awaiting = false
        private var unchecked = emptyMap<Pair<String?, String>, Triple<String, Unchecked, String?>>()
        private var waited: Pair<Set<Any>?, Set<Any>>? = null

        fun take(session: Session) {
            if (noted == null) {
                noted = session.files.values.associateWith { it.noted() }
                awaiting = actor in session.awaiting
                unchecked = session.untoldUnchecked.filterKeys { it.first == actor }
            }
        }

        fun waited(earlier: Set<Any>?, now: Set<Any>) {
            waited = earlier to now
        }

        fun restore(session: Session, record: Record, own: (FileState) -> Boolean) {
            noted.orEmpty().filterKeys(own).forEach { (state, noted) -> state.renote(noted) }
            session.awaiting = if (awaiting) session.awaiting + actor else session.awaiting - actor
            waited?.takeIf { (_, now) -> session.awaited[actor] === now }?.let { (earlier, _) -> session.awaited[actor] = earlier.orEmpty() }
            val later = session.untoldUnchecked.toMap()
            session.untoldUnchecked.clear()
            session.untoldUnchecked += unchecked
            session.untoldUnchecked += later
            record.once.forEach { (kind, key) -> session.told.forget(actor, kind, key) }
        }
    }

    private fun syncing(state: FileState): Wirings.Syncing? =
        state.current?.takeIf { it.analyses.keys.any(::resolves) }?.let { wirings.syncing(state.worktree, state.relPath) }

    private fun awaiting(session: Session, actor: String?, event: Event): String? {
        val waiting = ownership.mine(session, actor).mapNotNull { state -> syncing(state)?.let { state to it } }
        warm(session, waiting)
        val told = actor in session.awaiting
        session.awaiting = if (waiting.isEmpty()) session.awaiting - actor else session.awaiting + actor
        return if (told || waiting.isEmpty()) null else awaiting(waiting, event, finishing = false)
    }

    private fun warm(session: Session, waiting: List<Pair<FileState, Wirings.Syncing>>) {
        for ((pending, files) in waiting.groupBy { it.second.pending }) {
            val worktrees = files.map { it.first.worktree }.distinct()
            val planned =
                pending !in session.warming && files.first().second.whenEnded { background.execute { warmed(session, pending, worktrees) } }
            if (planned) {
                session.warming += pending
            }
        }
    }

    private fun warmed(session: Session, pending: Any, worktrees: List<Worktree>) {
        val wired = worktrees.associateWith(wirings::of)
        session.turn.withLock {
            session.warming -= pending
            if (!session.resting) {
                rewire(session, session.files.values.filter { it.edited && it.worktree in worktrees }, wired)
            }
        }
    }

    private fun unbuilt(session: Session, actor: String?, event: Event): String? {
        val lacking =
            ownership.mine(session, actor).mapNotNull { state ->
                val current = state.current ?: return@mapNotNull null
                val unsynced = unsynced(state, current)
                val analyses = current.analyses.filterKeys { !unsynced || !resolves(it) }.values
                val unbuilt = analyses.mapNotNull { it.getNow(null)?.verdict }.flatMap { it.unbuilt }.distinct()
                val told = state.lacking
                if (unbuilt.isNotEmpty() || analyses.all { it.isDone }) {
                    state.lacking = unbuilt
                }
                state.takeIf { unbuilt.isNotEmpty() && unbuilt != told }
            }
        if (lacking.isEmpty()) {
            return null
        }
        lacking.forEach { it.mark(Mark.UNANALYZED) }
        return wording.unbuilt(lacking.map { it.worktree.root.resolve(it.relPath) }, lacking.flatMap { it.lacking }.distinct(), event.cwd)
    }

    private fun unchecked(session: Session, actor: String?, record: Record): String? {
        val mine = session.untoldUnchecked.filterKeys { it.first == actor }
        val due = mine.values.toList()
        session.untoldUnchecked -= mine.keys
        record.unchecked += due.flatMap { it.second.rules }
        return due.takeIf { it.isNotEmpty() }?.joinToString("") { (analyzer, unchecked, said) -> wording.unchecked(analyzer, unchecked, said) }
    }

    private fun unchecked(session: Session, state: FileState, analyzer: String, analysis: Analysis) {
        val unchecked = analysis.verdict.unchecked ?: return
        val actor = ownership.answering(session, state)
        val key = "$analyzer|${state.worktree.root}|${unchecked.module}|${unchecked.rules.joinToString(",")}"
        if (session.told.first(actor, Once.UNCHECKED, key)) {
            session.untoldUnchecked[actor to key] = Triple(analyzer, unchecked, analysis.verdict.note)
        }
    }

    private fun awaiting(waiting: List<Pair<FileState, Wirings.Syncing>>, event: Event, finishing: Boolean): String {
        val states = waiting.map { it.first }
        return wording.awaiting(
            states.map { it.worktree.root.resolve(it.relPath) },
            states.map { it.worktree.root }.distinct(),
            waiting.first().second,
            event.cwd,
            finishing
        )
    }

    private fun greet(session: Session, concerned: List<Checkout>): String? =
        concerned
            .firstOrNull()
            ?.let { wirings.of(it.worktree).tasks }
            ?.let { tasks -> wording.standing(tasks.common(), tasks.also(), tasks.exceptions()) }
            ?.also { session.told.first(null, Once.STANDING, "") }

    private fun recheck(session: Session, concerned: List<Worktree>, states: () -> Collection<FileState>) {
        val checkouts = (concerned + states().map { it.worktree }).distinct()
        val wired =
            session.away {
                checkouts.mapNotNull { worktree ->
                    try {
                        worktree to wirings.of(worktree)
                    } catch (failure: Exception) {
                        failed("reading the wiring of ${worktree.root} as an event begins", failure)
                        null
                    }
                }
            }
        rewire(session, states(), wired.toMap())
    }

    private fun rewire(session: Session, states: Collection<FileState>, wired: Map<Worktree, Wiring>) {
        for (state in states) {
            val wiring = wired[state.worktree] ?: continue
            if (listOfNotNull(state.baseline, state.current).any { it.wiring !== wiring }) {
                later(session, state)
            }
        }
    }

    private fun wired(session: Session, worktrees: List<Worktree>, deadline: Duration): Map<Worktree, Wiring> {
        val span = Span.current()
        val known = worktrees.distinct().associateWith(wirings::known)
        val reads = known.filterValues { it == null }.mapValues { (worktree, _) -> reading(worktree, span) }
        val read = session.away { reads.mapValues { (_, wiring) -> await(wiring, deadline, steady) } }
        return (known + read).mapNotNull { (worktree, wiring) -> wiring?.let { worktree to it } }.toMap()
    }

    private fun reading(worktree: Worktree, span: Span?): CompletableFuture<Wiring> =
        CompletableFuture.supplyAsync({ within(span) { wirings.of(worktree) } }, background)

    private fun <T> within(span: Span?, block: () -> T): T =
        if (span == null) block() else span.during(block)

    private fun before(session: Session, event: Event) {
        for (file in event.edited) {
            val state = state(session, file) ?: continue
            val disk = readSource(file)
            if (disk != null || file.notExists()) {
                baselineLater(session, state, disk, known = true)
            }
            event.proposed(disk)?.let { apart { scheduler.submit(Target(state.worktree, state.relPath, it), holder = session.id) } }
        }
    }

    /**
     * Record the edit and the current file contents before planning. Planning releases the session lock, so another thread can read the session
     * before planning finishes.
     */
    private fun after(session: Session, event: Event): Boolean {
        event.read?.let { file ->
            val (worktree, relPath) = worktrees.find(file) ?: return@let
            val content = readSource(file)
            if (content != null && worktree.root.resolve(relPath) !in session.files) {
                apart { scheduler.submit(Target(worktree, relPath, content, read = true), holder = session.id) }
            }
        }
        val edited = mutableSetOf<FileState>()
        for (file in event.edited) {
            val state = state(session, file) ?: continue
            val stamped = runCatching { Files.getLastModifiedTime(state.worktree.root.resolve(state.relPath)) }.getOrNull()
            val disk = readSource(file) ?: continue
            val traced = state.baselineKnown
            if (!traced) {
                state.baselineKnown = true
                state.untraced = true
            }
            state.edited = true
            ownership.edits(state, event.agent)
            stamped?.let { session.checkouts[state.worktree.root]?.seen?.put(state.relPath, it) }
            sessions.claims.edits(session, state.worktree.root.resolve(state.relPath))
            hold(state, disk)
            try {
                planHere(session, state, traced, stamped)
            } catch (failure: Exception) {
                failed("planning the analyses of ${state.relPath} in ${state.worktree.root}", failure)
                again(session, state, traced, stamped)
            }
            edited += state
        }
        replan(session, edited)
        return edited.isNotEmpty()
    }

    private fun again(session: Session, state: FileState, traced: Boolean, stamped: FileTime?) {
        apart {
            session.turn.withLock {
                try {
                    readSource(state.worktree.root.resolve(state.relPath))?.let { hold(state, it) }
                    planHere(session, state, traced, stamped)
                } catch (failure: Exception) {
                    failed("planning the analyses of ${state.relPath} in ${state.worktree.root}", failure)
                    state.needed = true
                    later(session, state)
                }
            }
        }
    }

    private fun hold(state: FileState, content: String) {
        if (state.current?.content != content) {
            state.current = unplanned(state, content)
        }
    }

    private fun unplanned(state: FileState, content: String): Snapshot =
        Snapshot(content, wirings.known(state.worktree), null, roster)

    /**
     * The caller must hold the session lock. Both the baseline read and planning temporarily release it.
     */
    private fun planHere(session: Session, state: FileState, traced: Boolean, stamped: FileTime?) {
        val done = CompletableFuture<Unit>()
        state.upkeep = state.upkeep.handle { _, _ -> }.thenCombine(done) { _, _ -> }
        try {
            if (!traced) {
                state.tracing = true
                val committed =
                    try {
                        session.away { earlier(session, state, stamped) }
                    } finally {
                        state.tracing = false
                    }
                state.untraced = committed == null
                state.baseline = committed?.get(state.relPath)?.let { unplanned(state, it) }
            }
            wirings.need(state.worktree, state.relPath)
            for (snapshot in listOfNotNull(state.baseline, state.current)) {
                val planned =
                    session.away {
                        val wiring = wirings.of(state.worktree)
                        Snapshot(snapshot.content, wiring, started(state, snapshot.content), roster)
                    }
                take(state, snapshot, planned)
            }
        } finally {
            done.complete(Unit)
        }
    }

    private fun earlier(session: Session, state: FileState, stamped: FileTime?): Map<String, String>? {
        val checkout = session.checkouts.getValue(state.worktree.root)
        val differed = runCatching { checkout.differed.getNow(null) }.getOrNull()
        val then = differed?.stamps?.get(state.relPath)
        return if (differed != null && then != null && then != stamped && then <= FileTime.from(checkout.entered)) {
            differed.contents[state.relPath]?.let { mapOf(state.relPath to it) }
        } else {
            read.committed(state.worktree.root, "HEAD", listOf(state.relPath))
        }
    }

    private fun apart(work: () -> Unit) {
        val done = CompletableFuture<Unit>()
        pending += done
        background.execute {
            try {
                work()
            } finally {
                pending -= done
                done.complete(Unit)
            }
        }
    }

    private fun stop(session: Session, event: Event, record: Record, fresh: MutableList<Told>, before: Before): String? =
        Span().use { span -> span.during { ended(session, event, record, fresh, span, before) } }

    private fun ended(session: Session, event: Event, record: Record, fresh: MutableList<Told>, span: Span, before: Before): String? {
        val asked = steady()
        val deadline = asked + settings.stopWait
        val actor = event.agent
        var looks =
            session.checkouts.values.filter { looks(session, actor, it) }.mapNotNull { checkout ->
                val known = checkout.looked && event.harness.setup.tellsEveryCall
                val taken = if (known) checkout.taken.takeIf { checkout.survey != null } else look(session, checkout, null)
                taken?.let { checkout to it }
            }
        val unlooked = mutableListOf<Path>()
        while (looks.isNotEmpty()) {
            val under = looks
            session.away { under.forEach { (_, taken) -> await(taken, deadline, steady) } }
            unlooked += under.filter { (_, taken) -> !taken.isDone }.map { it.first.worktree.root }
            val partial = under.filter { (checkout, taken) -> taken.isDone && checkout.more }
            looks = partial.map { (checkout, _) -> checkout to look(session, checkout, null) }
        }
        val looked = steady()
        stats.record("tree state at stop µs", looked - asked)
        val owned = { ownership.mine(session, actor) }
        val first = wired(session, owned().map { it.worktree }, deadline)
        rewire(session, owned(), first)
        val unasked = outdated(owned().filter { it.worktree in first })
        session.away { unasked.forEach { wirings.need(it.worktree, it.relPath) } }
        val rewired = steady()
        stats.record("wiring at stop µs", rewired - looked)
        val read = owned().filter { it.worktree in first }
        val holds = { state: FileState -> unresolved(state, alone(session, state)).values.any { it.isNotEmpty() } }
        val suspects = read.filter(holds)
        (suspects + (read - suspects.toSet())).forEach { refreshLater(session, it) }
        record.resolved = read.filter { it.current != null && it.current === it.baseline }.sumOf { restored(session, it) }
        val mine = { owned().filter { it.worktree in first } }
        val plannable = { states: List<FileState> -> states.filter { !it.unplanned() } }
        val awaited = { states: List<FileState> -> states.filter { it.at(Mark.UNFINISHED) == null || !it.passable() } }
        finish(session, deadline, analyses = false) { plannable(suspects) }
        var held = suspects.any { it.edited && it.upkeep.isDone && holds(it) }
        var began = rewired
        var planning = Duration.ZERO
        var syncing = Duration.ZERO
        var gathering = Duration.ZERO
        var second = emptyMap<Worktree, Wiring>()
        val known = { mine().filter { it.worktree in second } }
        var rewritten: List<FileState>
        do {
            if (!held) {
                finish(session, deadline, analyses = false) { plannable(mine()) }
            }
            val planned = steady()
            planning += planned - began
            val waited = if (held) emptyList() else settle(session, actor, mine(), deadline, before)
            val synced = steady()
            syncing += synced - planned
            second = wired(session, mine().map { it.worktree }, deadline)
            rewire(session, mine(), second)
            fresh += gather(session, if (held) synced else deadline, record, known) { awaited(known()) - waited.toSet() }
            rewritten = reread(session, deadline, record, fresh, known)
            began = steady()
            gathering += began - synced
            val unheld = held && known().none(holds)
            if (unheld) {
                held = false
                record.waitAgain()
            }
        } while (unheld)
        before.take(session)
        stats.record("planning at stop µs", planning)
        stats.record("sync wait at stop µs", syncing)
        stats.record("gather at stop µs", gathering)
        val edited = known()
        record.steps =
            StopSteps(
                scans = (looked - asked).toMicros(),
                wiring = (rewired - looked).toMicros(),
                planning = planning.toMicros(),
                sync = syncing.toMicros(),
                gather = gathering.toMicros(),
                files = edited.size,
            )
        val replanning = edited.filter { !it.upkeep.isDone }
        if (replanning.isNotEmpty()) {
            record.pending += replanning.size
            record.late += UNPLANNED
        }
        val gone = edited.filter { it.current != null && it.worktree.root.resolve(it.relPath).notExists() }
        gone.forEach { it.current = null }
        fresh.removeAll { told -> gone.any { it.worktree.root.resolve(it.relPath) == told.file } }
        val byState = edited.associateWith { unresolved(it, alone(session, it)) }
        val unresolved = byState.flatMap { (state, findings) -> findings.values.flatten().map { told(state, it) } }
        record.unresolved = unresolved.size
        record.resolved += byState.entries.sumOf { (state, findings) -> resolved(state, findings) }
        session.left = unresolved
        val holding = byState.filterValues { found -> found.values.any { it.isNotEmpty() } }.keys
        val waiting = edited.mapNotNull { state -> syncing(state)?.let { state to it } }
        val facts =
            edited.map { state ->
                val found = if (state in holding) null else unanalyzed(session, state)
                AtEnd(
                    state,
                    holding = state in holding,
                    waiting = waiting.any { it.first === state },
                    gone = state in gone,
                    unanalyzed = found,
                    retrying = found?.unsettled == true && retrying(state),
                    told = state.marked(Mark.UNANALYZED),
                )
            }
        val ending = conclude(facts, replanning + record.unfinished + rewritten) { it.passable() }
        record.unanalyzed = ending.unanalyzed
        val unplaced =
            (edited - gone.toSet())
                .associateWith { unplaced(session, it) }
                .filter { (state, found) -> found.any { it.second !in state.unplaced } }
        val reason =
            when {
                event.held -> null

                holding.isNotEmpty() -> {
                    record.hold += SAID_FINDINGS
                    remaining(byState.filterKeys { it in holding }, event, record, fresh)
                }

                waiting.isNotEmpty() -> {
                    record.hold += SAID_SYNC
                    awaiting(waiting, event, finishing = true).also { session.awaiting += actor }
                }

                else -> settled(session, ending.untold).takeIf { it.isNotEmpty() }?.let { unanalyzed(it, event, record.hold) }
            }
        val undone = ending.undone
        record.passed = ending.passed
        ending.late.forEach { it.unfinished() }
        val unwired = owned().map { it.worktree }.distinct().filter { it !in second }.map { it.root }
        val unread = (unlooked + unwired).distinct()
        val unanswered =
            session.checkouts.values
                .filter { looks(session, actor, it) && it.unanswered && !it.saidUnanswered }
                .map { it.worktree.root }
                .filter { it !in unread }
        record.unread = unread.size + unanswered.size
        record.replanned = span.counted(PLANNED)
        stats.record("files of the session at stop", edited.size.toLong())
        stats.record("files planned again at stop", record.replanned.toLong())
        stats.record("files passed unfinished at stop", record.passed.toLong())
        if (event.held) {
            val kinds = listOfNotNull(SAID_FINDINGS.takeIf { holding.isNotEmpty() }, SAID_SYNC.takeIf { waiting.isNotEmpty() })
            carry(session, record, fresh, kinds, ending, unread, unanswered, unplaced.keys.toList())
            return null
        }
        unanswered.forEach { session.checkouts.getValue(it).saidUnanswered = true }
        val (lost, silent) = unanswered.partition { session.checkouts.getValue(it).partial }
        if (unplaced.isNotEmpty()) {
            record.hold += SAID_UNPLACED
        }
        val said =
            listOfNotNull(
                reason,
                unplaced.takeIf { it.isNotEmpty() }?.let { unplaced(it, event, record.shown) },
                undone.takeIf { it.isNotEmpty() }?.let { unfinished(it, event) },
                unread.takeIf { it.isNotEmpty() }?.let { wording.unread(it, settings.stopWait, event.cwd) },
                silent.takeIf { it.isNotEmpty() }?.let { wording.unanswered(it, event.cwd) },
                lost.takeIf { it.isNotEmpty() }?.let { wording.lost(it, event.cwd) },
            )
        if (undone.isNotEmpty()) {
            record.hold += SAID_UNFINISHED
        }
        if (unread.isNotEmpty()) {
            record.hold += SAID_UNREAD
        }
        if (silent.isNotEmpty()) {
            record.hold += SAID_UNANSWERED
        }
        if (lost.isNotEmpty()) {
            record.hold += SAID_LOST
        }
        return said.lastOrNull()?.let { last -> said.dropLast(1).joinToString("") { "${it.trimEnd('\n')}\n" } + last }
    }

    private fun looks(session: Session, actor: String?, checkout: Checkout): Boolean =
        session.scopes.holds(actor, checkout.worktree.root) && (actor == null || checkout.commander == actor)

    private fun reread(
        session: Session,
        deadline: Duration,
        record: Record,
        fresh: MutableList<Told>,
        known: () -> List<FileState>,
    ): List<FileState> {
        while (true) {
            val stale =
                known().filter { state ->
                    state.current?.let { readSource(state.worktree.root.resolve(state.relPath)) != it.content } == true
                }
            stale.forEach { refreshLater(session, it) }
            val written = (stale + record.rewritten).distinct()
            record.rewritten.clear()
            for (state in written) {
                val told = record.delivered.filter { it.first === state }
                state.delivered -= told.map { it.third }.toSet()
                record.delivered -= told.toSet()
                record.unfinished -= state
                fresh.removeAll { it.file == state.worktree.root.resolve(state.relPath) }
            }
            if (written.isEmpty() || deadline <= steady()) {
                return written.filter { it.outstanding().isNotEmpty() }
            }
            fresh += gather(session, deadline, record, known) { written }
        }
    }

    private fun carry(
        session: Session,
        record: Record,
        fresh: MutableList<Told>,
        kinds: List<String>,
        ending: Ending<FileState>,
        unread: List<Path>,
        unanswered: List<Path>,
        unplaced: List<FileState>,
    ) {
        retract(record, fresh)
        val untold = ending.untold.map { it.first }
        val (lost, silent) = unanswered.partition { session.checkouts.getValue(it).partial }
        record.carried += kinds
        record.carried +=
            listOfNotNull(
                SAID_UNANALYZED.takeIf { untold.isNotEmpty() },
                SAID_UNPLACED.takeIf { unplaced.isNotEmpty() },
                SAID_UNFINISHED.takeIf { ending.undone.isNotEmpty() },
                SAID_UNREAD.takeIf { unread.isNotEmpty() },
                SAID_UNANSWERED.takeIf { silent.isNotEmpty() },
                SAID_LOST.takeIf { lost.isNotEmpty() },
            )
        val before = session.carried
        session.carried =
            Carried(
                (before?.undone.orEmpty() + ending.undone).distinct(),
                (before?.unanalyzed.orEmpty() + untold).distinct(),
                (before?.unread.orEmpty() + unread + unanswered).distinct(),
                (before?.unplaced.orEmpty() + unplaced).distinct(),
            )
    }

    private fun carried(session: Session, event: Event): List<Pair<String, String>> {
        val carried = session.carried ?: return emptyList()
        session.carried = null
        val mine = ownership.mine(session, null).toSet()
        val left = (carried.undone + carried.unanalyzed).distinct().filter { it in mine && it.current != null }
        val undone = left.filter { it.outstanding().isNotEmpty() }
        val (unsettled, failed) =
            (left - undone.toSet())
                .mapNotNull { state -> unanalyzed(session, state)?.let { state to it } }
                .partition { it.second.unsettled }
        val (silent, late) =
            carried.unread
                .filter { session.scopes.holds(null, it) }
                .mapNotNull { session.checkouts[it] }
                .partition { it.survey == null && it.unanswered }
        val unread = late.filter { it.survey != null || wirings.known(it.worktree) == null }.map { it.worktree.root }
        val (lost, unanswered) = silent.filter { !it.saidUnanswered }.partition { it.partial }
        (lost + unanswered).forEach { it.saidUnanswered = true }
        val unplaced =
            carried.unplaced
                .filter { it in mine && it.current != null }
                .associateWith { unplaced(session, it) }
                .filter { (state, found) -> found.any { it.second !in state.unplaced } }
        unsettled.forEach { (state, _) -> state.mark(Mark.UNANALYZED) }
        val rest =
            listOfNotNull(
                failed.takeIf { it.isNotEmpty() }?.let { SAID_UNANALYZED to unanalyzed(it, event, mutableListOf()) },
                unplaced.takeIf { it.isNotEmpty() }?.let { SAID_UNPLACED to unplaced(it, event, mutableListOf()) },
                undone.takeIf { it.isNotEmpty() }?.let { SAID_UNFINISHED to unfinished(it, event) },
                unread.takeIf { it.isNotEmpty() }?.let { SAID_UNREAD to wording.unread(it, settings.stopWait, event.cwd) },
                unanswered.map { it.worktree.root }.takeIf { it.isNotEmpty() }?.let { SAID_UNANSWERED to wording.unanswered(it, event.cwd) },
                lost.map { it.worktree.root }.takeIf { it.isNotEmpty() }?.let { SAID_LOST to wording.lost(it, event.cwd) },
            )
        return changing(unsettled, event) + rest
    }

    private fun retract(record: Record, fresh: MutableList<Told>) {
        record.delivered.groupBy({ it.first }) { (_, finding, key) -> finding to key }.forEach { (state, taken) ->
            state.delivered -= taken.map { it.second }.toSet()
            state.current?.untold?.addAll(0, taken)
        }
        record.delivered.clear()
        fresh.clear()
    }

    private fun remaining(held: Map<FileState, Map<String, List<Finding>>>, event: Event, record: Record, fresh: MutableList<Told>): String {
        retract(record, fresh)
        val files = held.keys.sortedBy { it.worktree.root.resolve(it.relPath).toString() }
        val standing =
            files.flatMap { state ->
                val lines = state.current?.content?.lines().orEmpty()
                held
                    .getValue(state)
                    .flatMap { (analyzer, findings) -> findings.zip(keys(analyzer, findings, lines)) }
                    .sortedWith(compareBy({ it.first.line }, { it.first.column }))
                    .map { (finding, key) -> Triple(state, finding, key) }
            }
        val listed = standing.take(MAX_TOLD)
        for ((state, finding, key) in listed) {
            if (state.delivered.add(key)) {
                record.delivered += Triple(state, finding, key)
                fresh += told(state, finding)
            }
            state.current?.untold?.removeAll { it.second == key }
        }
        record.later = files.sumOf { it.current?.untold?.size ?: 0 }
        record.shown += listed.map { told(it.first, it.second) }
        return wording.remaining(
            listed.map { told(it.first, it.second) },
            standing.size - listed.size,
            files.map { it.worktree.root.resolve(it.relPath) },
            files.map { it.worktree.root }.distinct(),
            event.cwd,
        )
    }

    private fun restored(session: Session, state: FileState): Int {
        val gone = state.delivered.size
        session.checkouts[state.worktree.root]?.seen?.remove(state.relPath)
        state.delivered.clear()
        state.unplaced.clear()
        state.unmark()
        state.edited = false
        return gone
    }

    private fun named(state: FileState, found: Unanalyzed): Boolean =
        found.unsettled && state.marked(Mark.UNFINISHED)

    private fun rebuilt(session: Session, actor: String?, event: Event): List<Pair<String, String>> {
        val given =
            ownership
                .mine(session, actor)
                .filter { state -> !state.marked(Mark.UNANALYZED) && !retrying(state) }
                .mapNotNull { state -> unanalyzed(session, state)?.takeIf { named(state, it) }?.let { state to it } }
        given.forEach { (state, _) -> state.mark(Mark.UNANALYZED) }
        return changing(given, event)
    }

    private fun changing(files: List<Pair<FileState, Unanalyzed>>, event: Event): List<Pair<String, String>> {
        val (silent, changed) = files.partition { it.second.unanswered }
        val (outrun, rebuilt) = changed.partition { it.second.outrun }
        val paths = { of: List<Pair<FileState, Unanalyzed>> -> of.map { (state, _) -> state.worktree.root.resolve(state.relPath) } }
        return listOfNotNull(
            rebuilt.takeIf { it.isNotEmpty() }?.let { SAID_REBUILDING to wording.rebuilding(paths(it), event.cwd) },
            outrun.takeIf { it.isNotEmpty() }?.let { SAID_OUTRUN to wording.outrun(paths(it), event.cwd) },
            silent.takeIf { it.isNotEmpty() }?.let { SAID_SILENT to wording.silent(paths(it), event.cwd) },
        )
    }

    private fun retrying(state: FileState): Boolean {
        val retry = state.retry?.takeIf { it.content == state.current?.content } ?: return sighted[state]?.of(state) == true
        return retry.tries < RETRIES && Duration.between(retry.since, clock.instant()) < RETRY_LIMIT
    }

    private fun started(state: FileState, content: String, only: Collection<String> = scheduler.ids): Map<String, CompletableFuture<Analysis>> {
        val started = scheduler.submit(Target(state.worktree, state.relPath, content), only, state.holder)
        started.values.forEach { analysis ->
            analysis.thenAccept {
                if (it.verdict.unsettled) {
                    sighted.compute(state) { _, seen -> seen?.takeIf { it.of(state) } ?: Sighting(content, it.verdict.watch) }
                    arm()
                }
            }
        }
        return started
    }

    private fun arm() {
        if (armed.compareAndSet(false, true)) {
            deadlines.after(SETTLE, ::tick)
        }
    }

    private fun tick() {
        armed.set(false)
        val now = clock.instant()
        for (state in sighted.keys + settling) {
            val session = sessions.known(state.holder)
            if (session == null) {
                sighted -= state
                settling -= state
            } else {
                session.turn.withLock {
                    try {
                        settle(session, state, now)
                    } catch (failure: Exception) {
                        state.retry = null
                        sighted -= state
                        settling -= state
                        failed("looking again at ${state.relPath} in ${state.worktree.root}, which a build unsettled", failure)
                    }
                }
            }
        }
        if (settling.isNotEmpty()) {
            arm()
        }
    }

    private class Sighting(
        val content: String,
        val watch: Path?
    ) {
        fun of(state: FileState): Boolean =
            listOfNotNull(state.baseline, state.current).any { snapshot ->
                snapshot.content == content && snapshot.analyses.values.any { it.getNow(null)?.verdict?.unsettled == true }
            }
    }

    private fun settle(session: Session, state: FileState, now: Instant) {
        val sighting = sighted.remove(state)?.takeIf { it.of(state) }
        val content = state.current?.content
        val unsynced = { wirings.outdated(state.worktree, state.relPath).isNotEmpty() }
        if (content == null || session.resting || !state.edited || unsynced()) {
            state.retry = null
            settling -= state
            return
        }
        val retry = state.retry?.takeIf { it.content == content } ?: sighting?.let { Retry(content, now) }
        state.retry = retry
        if (retry == null || retry.tries >= RETRIES || Duration.between(retry.since, now) >= RETRY_LIMIT) {
            settling -= state
            return
        }
        if (sighting != null) {
            retry.watch = sighting.watch
            retry.seen = held(retry.watch, now)
            settling += state
        } else if (state in settling) {
            val holds = held(retry.watch, now)
            if (holds != null && holds == retry.seen) {
                retry.tries++
                settling -= state
                later(session, state)
            } else {
                retry.seen = holds
            }
        }
    }

    private fun held(path: Path?, now: Instant): String? =
        when {
            path == null -> ""
            path.isDirectory() -> ClassListing.of(listOf(path), now).contents
            else -> runCatching { "${Files.size(path)} ${Files.getLastModifiedTime(path)}" }.getOrNull()
        }

    private fun unfinished(states: List<FileState>, event: Event): String =
        wording.unfinished(
            states.map { it.worktree.root.resolve(it.relPath) },
            states.map { it.worktree.root }.distinct(),
            event.cwd,
        )

    private fun settle(session: Session, actor: String?, states: List<FileState>, deadline: Duration, before: Before): List<FileState> {
        val syncing = states.mapNotNull { state -> syncing(state)?.let { state to it } }
        val earlier = session.awaited.values.flatten()
        val waited = syncing.filter { (_, sync) -> sync.pending in earlier || outlasts(sync, deadline) }.map { it.first }
        val now = syncing.map { it.second.pending }.toSet()
        before.waited(session.awaited[actor], now)
        session.awaited[actor] = now
        session.away {
            syncing
                .filter { (state, _) -> state !in waited }
                .forEach { (state, _) -> wirings.settle(state.worktree, state.relPath, (deadline - steady()).coerceAtLeast(Duration.ZERO)) }
        }
        return waited
    }

    private fun outlasts(sync: Wirings.Syncing, deadline: Duration): Boolean =
        sync.usual?.let { it - sync.elapsed > deadline - steady() } == true

    private fun answered(session: Session): Set<Path> =
        session.files.values.filter { it.edited }.mapTo(mutableSetOf()) { it.worktree.root }

    private fun wired(checkout: Checkout, look: CompletableFuture<Survey?>, answered: Set<Path>): Boolean =
        checkout.worktree.root in answered || runCatching { look.getNow(null) }.getOrNull()?.changed?.isNotEmpty() == true

    private fun settled(session: Session, untold: List<Pair<FileState, Unanalyzed>>): List<Pair<FileState, Unanalyzed>> {
        val candidates = untold.filter { (state, _) -> !state.marked(Mark.SPARED) }
        val rewritten = candidates.map { it.first.worktree.root }.distinct().filter(::rewriting)
        val spared = candidates.filter { it.first.worktree.root in rewritten }
        spared.forEach { (state, _) -> state.mark(Mark.SPARED) }
        rewritten.forEach { session.checkouts[it]?.rewritten = true }
        return untold - spared.toSet()
    }

    private fun revisit(session: Session) {
        for (checkout in session.checkouts.values.filter { it.rewritten && !rewriting(it.worktree.root) }) {
            checkout.rewritten = false
            checkout.looked = false
            session.files.values.filter { it.edited && it.worktree.root == checkout.worktree.root }.forEach { refreshLater(session, it) }
        }
    }

    private fun unanalyzed(session: Session, state: FileState): Unanalyzed? =
        state.current?.let { current ->
            val syncs = { syncs(state, current) }
            unasked(state, current)
                ?: current.unanalyzed(::resolves, syncs)
                ?: current.unmeasured(state.baseline, alone(session, state), ::resolves, !state.untraced, state.shared, syncs)
        }

    private fun unanalyzed(untold: List<Pair<FileState, Unanalyzed>>, event: Event, kinds: MutableList<String>): String {
        untold.forEach { (state, _) -> state.mark(Mark.UNANALYZED) }
        val (unsettled, failed) = untold.partition { it.second.unsettled }
        val moving = changing(unsettled, event)
        kinds += moving.map { it.first }
        if (failed.isNotEmpty()) {
            kinds += SAID_UNANALYZED
        }
        val notices =
            listOfNotNull(
                moving.joinToString("") { it.second }.takeIf { it.isNotEmpty() },
                failed
                    .groupBy { (state, found) -> Triple(found.said, found.why, state.worktree.root) }
                    .values
                    .joinToString("") { unanalyzed(it, event.cwd) }
                    .takeIf { it.isNotEmpty() },
            )
        return notices.joinToString("")
    }

    private fun unanalyzed(failed: List<Pair<FileState, Unanalyzed>>, cwd: Path?): String {
        val analyzers = failed.flatMap { it.second.analyzers }.distinct()
        val table = wirings.of(failed.first().first.worktree).tasks
        val tasks = table.common().filter { task -> table.covered[task].orEmpty().any { it in analyzers } }
        val files = failed.map { (state, _) -> state.worktree.root.resolve(state.relPath) }
        val first = failed.first()
        val builders = failed.flatMap { it.second.builders }.distinct()
        return wording.unanalyzed(files, first.second.said, first.second.why, builders, tasks, first.first.worktree.root, cwd)
    }

    fun left(id: String): List<Told> =
        sessions.get(id).left

    private fun gather(
        session: Session,
        deadline: Duration,
        record: Record,
        owned: () -> Collection<FileState>,
        awaited: () -> Collection<FileState>,
    ): List<Told> {
        finish(session, deadline, analyses = true, awaited)
        val fresh = mutableListOf<Told>()
        val unsettled = session.checkouts.values.any { it.survey != null }
        for (state in owned()) {
            val current = state.current ?: continue
            if (!current.planned || state.tracing || state.baseline?.planned == false) {
                record.pending++
                record.late += UNPLANNED
                record.unfinished += state
                continue
            }
            val lines by lazy { current.content.lines() }
            val unsynced = unsynced(state, current)
            for (analyzer in current.analyses.keys - current.folded) {
                if (unsynced && resolves(analyzer)) {
                    record.pending++
                    record.late += analyzer
                    continue
                }
                val known = !state.untraced
                when (val reading = current.introduced(analyzer, state.baseline, AT_ONCE, alone(session, state), known, state.shared)) {
                    Reading.Pending -> {
                        record.pending++
                        record.late += analyzer
                        record.unfinished += state
                        continue
                    }

                    is Reading.Findings ->
                        current.untold += reading.list.zip(keys(analyzer, reading.list, lines)).filter { it.second !in state.delivered }

                    is Reading.Unreliable -> record.withheld += reading.withheld
                }
                current.folded += analyzer
                val analysis = current.analyses.getValue(analyzer).join()
                val retries = state.retry?.takeIf { it.content == current.content && !analysis.verdict.unsettled }?.tries
                record.note(state.relPath, analyzer, analysis, retries?.takeIf { it > 0 })
                unchecked(session, state, analyzer, analysis)
            }
            val room = current.untold.filter { !unsettled || it.first.analyzer != COMPILER }.take(MAX_TOLD - fresh.size)
            if (room.isNotEmpty() && readSource(state.worktree.root.resolve(state.relPath)) != current.content) {
                refreshLater(session, state)
                record.rewritten += state
                continue
            }
            room.forEach { (finding, key) ->
                state.delivered += key
                record.delivered += Triple(state, finding, key)
                fresh += told(state, finding)
            }
            current.untold -= room.toSet()
            record.later += current.untold.size
        }
        return fresh
    }

    private fun finish(session: Session, deadline: Duration, analyses: Boolean, states: () -> Collection<FileState>) {
        while (true) {
            val waited = states().flatMap { state -> if (analyses) state.outstanding() else listOf(state.upkeep).filter { !it.isDone } }
            val remaining = deadline - steady()
            if (waited.isEmpty() || !remaining.isPositive) {
                return
            }
            session.away {
                try {
                    CompletableFuture.allOf(*waited.toTypedArray()).get(remaining.toNanos(), TimeUnit.NANOSECONDS)
                } catch (_: ExecutionException) {
                } catch (_: TimeoutException) {
                }
            }
        }
    }

    fun settle(id: String) {
        looked(id)
        settle()
    }

    fun looked(id: String) {
        sessions.get(id).checkouts.values.toList().forEach { checkout -> checkout.taken?.handle { _, _ -> }?.join() }
    }

    fun entered(id: String) {
        sessions.get(id).checkouts.values.toList().forEach { checkout -> checkout.differed.handle { _, _ -> }.join() }
    }

    fun settle() {
        while (true) {
            val under = pending.toTypedArray().ifEmpty { return }
            under.forEach { it.handle { _, _ -> }.join() }
        }
    }

    private fun unresolved(state: FileState, alone: Boolean): Map<String, List<Finding>> {
        val current = state.current ?: return emptyMap()
        return current.unresolved(state.baseline, alone, unsynced(state, current), ::resolves, !state.untraced, state.shared)
    }

    private fun unplaced(session: Session, state: FileState): List<Pair<Finding, String>> {
        val current = state.current ?: return emptyList()
        val lines = current.content.lines()
        return current
            .unplaced(state.baseline, alone(session, state), unsynced(state, current), ::resolves, !state.untraced, state.shared)
            .flatMap { (analyzer, findings) -> findings.zip(keys(analyzer, findings, lines)) }
    }

    private fun unplaced(found: Map<FileState, List<Pair<Finding, String>>>, event: Event, listed: MutableList<Told>): String =
        listOf(false, true)
            .map { shared -> shared to found.filterKeys { it.shared == shared } }
            .filter { it.second.isNotEmpty() }
            .joinToString("") { (shared, files) -> unplaced(files, shared, event, listed) }

    private fun unplaced(found: Map<FileState, List<Pair<Finding, String>>>, shared: Boolean, event: Event, listed: MutableList<Told>): String {
        val files = found.keys.sortedBy { it.worktree.root.resolve(it.relPath).toString() }
        val untold =
            files.flatMap { state ->
                found
                    .getValue(state)
                    .filter { it.second !in state.unplaced }
                    .sortedWith(compareBy({ it.first.line }, { it.first.column }))
                    .map { told(state, it.first) }
            }
        files.forEach { state -> state.unplaced += found.getValue(state).map { it.second } }
        val shown = untold.take(MAX_TOLD)
        listed += shown
        val paths = files.map { it.worktree.root.resolve(it.relPath) }
        val checkouts = files.map { it.worktree.root }.distinct()
        return if (shared) {
            wording.shared(shown, untold.size - shown.size, paths, checkouts, event.cwd)
        } else {
            wording.unplaced(shown, untold.size - shown.size, paths, checkouts, event.cwd)
        }
    }

    private fun unsynced(state: FileState, current: Snapshot): Boolean =
        stale(state, current) || current.wiring !== wirings.of(state.worktree)

    private fun syncs(state: FileState, current: Snapshot): Boolean =
        syncing(state) != null || current.wiring !== wirings.of(state.worktree)

    private fun stale(state: FileState, current: Snapshot): Boolean =
        current.analyses.keys.any(::resolves) && wirings.outdated(state.worktree, state.relPath).isNotEmpty()

    private fun unasked(state: FileState, current: Snapshot): Unanalyzed? {
        val answered =
            current.analyses.filter { (analyzer, analysis) ->
                resolves(analyzer) &&
                    analysis.getNow(null)?.verdict?.outcome == Outcome.OK
            }
        if (answered.isEmpty() || !stale(state, current) || syncing(state) != null) {
            return null
        }
        val module = state.worktree.moduleOf(state.relPath).orEmpty()
        val failed = wirings.failed(state.worktree, state.relPath)?.told
        val standing = wirings.standing(state.worktree, state.relPath)
        return Unanalyzed(
            answered.keys.toList(),
            unsynced(module, sourcesOf(state.relPath, module), failed, standing),
            false,
            Why.SKIPPED,
            emptyList(),
        )
    }

    private fun outdated(states: List<FileState>): List<FileState> =
        states
            .map { state -> state to wirings.outdated(state.worktree, state.relPath) }
            .filter { (_, reasons) -> reasons.isNotEmpty() }
            .distinctBy { (state, reasons) -> Triple(state.worktree.root, state.worktree.moduleOf(state.relPath), reasons) }
            .map { it.first }

    private fun resolves(id: String): Boolean =
        roster.establishes(id, Ground.COMPILES)

    private fun alone(session: Session, state: FileState): Boolean =
        session.files.values.none { it.edited && it !== state && it.worktree.root == state.worktree.root }

    private fun resolved(state: FileState, present: Map<String, List<Finding>>): Int {
        val current = state.current
        val saying = current?.analyses?.keys.orEmpty().filter { current?.reading(it, AT_ONCE) is Reading.Findings }
        val lines = current?.content?.lines().orEmpty()
        val there = present.flatMapTo(mutableSetOf()) { (analyzer, findings) -> keys(analyzer, findings, lines) }
        val gone = state.delivered.filter { key -> key !in there && (current == null || saying.any { key.startsWith("$it|") }) }
        state.delivered -= gone.toSet()
        return gone.size
    }

    private fun enter(session: Session, event: Event): List<Checkout> {
        val concerned = event.command?.let { worktrees.concerned(it, event.cwd) } ?: listOfNotNull(event.cwd?.let(worktrees::at))
        return concerned.map { checkout(session, it) }
    }

    private fun checkout(session: Session, worktree: Worktree): Checkout =
        session.checkouts.getOrPut(worktree.root) {
            Checkout(worktree, stamps.instant()).also {
                it.commit = read.head(worktree.root)
                it.differed = CompletableFuture.supplyAsync({ read.entry(worktree.root) }, background)
            }
        }

    /**
     * Wait for the initial scans of the checkouts in [concerned] before letting the shell command run. Otherwise the scans
     * can count its edits as pre-existing changes.
     */
    private fun found(session: Session, concerned: List<Checkout>) {
        val unread = concerned.map { it.differed }.filter { !it.isDone }
        if (unread.isNotEmpty()) {
            session.away { unread.forEach { it.handle { _, _ -> }.join() } }
        }
    }

    private fun look(session: Session, checkout: Checkout, series: String?): CompletableFuture<Unit> {
        val asked = steady()
        val answered = answered(session)
        val span = Span.current()
        val look = survey(checkout)
        checkout.survey = look
        val taken =
            look.handleAsync(
                { _, _ ->
                    series?.let { stats.record(it, steady() - asked) }
                    within(span) {
                        if (wired(checkout, look, answered)) {
                            try {
                                wirings.of(checkout.worktree)
                            } catch (failure: Exception) {
                                failed("reading the wiring of ${checkout.worktree.root} before a look at it is taken in", failure)
                            }
                        }
                        session.turn.withLock { fold(session, checkout, look) }
                    }
                },
                background,
            )
        checkout.taken = taken
        return taken
    }

    private fun fold(session: Session, concerned: List<Checkout>, deadline: Duration) {
        for (checkout in concerned) {
            val look = checkout.survey ?: continue
            if (look.isDone || session.away { await(look, deadline, steady) } != null) {
                fold(session, checkout, look)
            }
        }
    }

    private fun fold(session: Session, checkout: Checkout, look: CompletableFuture<Survey?>) {
        if (checkout.survey === look) {
            checkout.survey = null
            val seen = checkout.seen.toMap()
            try {
                adopt(session, checkout, look.join())
            } catch (failure: Exception) {
                checkout.seen.clear()
                checkout.seen += seen
                checkout.looked = false
                checkout.more = false
                checkout.unanswered = true
                failed("taking in what a look at ${checkout.worktree.root} found", failure)
            }
        }
    }

    private fun survey(checkout: Checkout): CompletableFuture<Survey?> {
        checkout.looked = true
        checkout.lookStarted = steady()
        val since = checkout.commit
        val seen = checkout.seen.toMap()
        val entered = FileTime.from(checkout.entered)
        val differed = checkout.differed
        return CompletableFuture.supplyAsync(
            { read.survey(checkout.worktree.root, since, entered, runCatching { differed.join() }.getOrNull(), seen) },
            background,
        )
    }

    /**
     * Recheck the contents of edited files even when [survey] shows no change. A shell command can rewrite a file before the file
     * system clock ticks again.
     */
    private fun adopt(session: Session, checkout: Checkout, survey: Survey?) {
        checkout.looked = checkout.looked && survey?.whole == true
        checkout.more = survey?.whole == false
        val silent = survey == null && unanswerable(checkout.worktree.root)
        checkout.unanswered = checkout.untold(survey) || silent
        checkout.partial = !silent
        checkout.saidUnanswered = checkout.saidUnanswered && survey?.lost != false
        survey ?: return
        checkout.commit = survey.commit ?: checkout.commit
        val taken = checkout.seen.toMap()
        checkout.seen += survey.modified.filter { (relPath, written) -> taken[relPath]?.let { it >= written } != true }
        val owner = ownership.commander(session, checkout)
        val root = checkout.worktree.root
        val adopted = mutableSetOf<FileState>()
        val since = survey.modified.filter { (relPath, stamp) -> taken[relPath]?.let { it >= stamp } == true }.keys
        for ((relPath, before) in survey.changed) {
            val written = survey.modified[relPath]?.toInstant()
            if (relPath in since) {
                continue
            }
            val claim = sessions.claims.takes(session, root, root.resolve(relPath), written)
            if (claim == Claim.OTHERS) {
                continue
            }
            val state = state(session, root.resolve(relPath)) ?: continue
            baselineLater(session, state, before, relPath !in survey.unknown)
            state.shared = state.shared || claim == Claim.SHARED
            ownership.assign(session, state, owner, written)
            state.edited = true
            state.needed = true
            refreshLater(session, state)
            adopted += state
        }
        val unlisted =
            session.files.values.filter { state ->
                state.edited &&
                    state.worktree.root == root &&
                    state !in adopted &&
                    (state.relPath !in survey.changed || state.relPath in since)
            }
        for (state in unlisted) {
            if (readSource(root.resolve(state.relPath)) != state.current?.content) {
                if (state.relPath in survey.differing) {
                    ownership.assign(session, state, owner, checkout.seen[state.relPath]?.toInstant())
                    state.needed = true
                }
                refreshLater(session, state)
                adopted += state
            }
        }
        for (state in outpaced(session, checkout, adopted)) {
            state.needed = true
            later(session, state)
        }
        replan(session, adopted)
    }

    private fun outpaced(session: Session, checkout: Checkout, adopted: Set<FileState>): List<FileState> {
        val worktree = checkout.worktree
        val wiring = wirings.known(worktree) ?: return emptyList()
        return session.files.values.filter { state ->
            val analyses = state.current?.analyses.orEmpty()
            state.edited &&
                state.worktree.root == worktree.root &&
                state !in adopted &&
                analyses.keys.any(::resolves) &&
                analyses.values.none { it.getNow(null)?.verdict?.sync == true } &&
                wiring.outdated(state.relPath, worktree.moduleOf(state.relPath)).isNotEmpty()
        }
    }

    private fun unanswerable(root: Path): Boolean =
        gitDirectory(root) != null && !operationUnderWay(root)

    private fun replan(session: Session, changed: Set<FileState>) {
        for ((root, written) in changed.groupBy { it.worktree.root }) {
            val paths = written.map { it.relPath }
            session.files.values.filter { it.edited && it !in changed && it.worktree.root == root }.forEach { later(session, it, paths) }
        }
    }

    private fun later(session: Session, state: FileState, written: Collection<String>? = null) {
        if (state.queued) {
            state.written = state.written?.let { known -> written?.let { known + it } }
            return
        }
        state.queued = true
        state.written = written?.toSet()
        val batch = if (Span.current() == null) batches.computeIfAbsent(session) { Batch() } else null
        val span = batch?.span ?: Span.current()
        batch?.left?.incrementAndGet()
        val upkeep = state.upkeep.handleAsync({ _, _ -> kept(session, state, span, batch) }, background)
        state.upkeep = upkeep
        pending += upkeep
        upkeep.whenComplete { _, _ -> pending -= upkeep }
    }

    private fun kept(session: Session, state: FileState, span: Span?, batch: Batch?) {
        try {
            within(span) { keepUp(session, state) }
        } catch (failure: Throwable) {
            failed("planning the analyses of ${state.relPath} in ${state.worktree.root}", failure)
            throw failure
        } finally {
            if (batch != null && batch.left.decrementAndGet() == 0) {
                batch.span.close()
            }
        }
    }

    private fun keepUp(session: Session, state: FileState) {
        val (snapshots, needed, written) =
            session.turn.withLock {
                batches.remove(session)
                state.queued = false
                val needed = state.needed
                state.needed = false
                val written = state.written
                state.written = null
                val found = listOfNotNull(state.baseline, state.current).map { Planned(it, it.analyses.takeIf { _ -> it.planned }, it.wiring) }
                Triple(found, needed, written)
            }
        if (needed) {
            try {
                wirings.need(state.worktree, state.relPath)
            } catch (failure: Throwable) {
                session.turn.withLock { state.needed = true }
                throw failure
            }
        }
        session.planning.acquire()
        try {
            planning.acquire()
            try {
                var counted = false
                for (planned in snapshots) {
                    val snapshot = planned.snapshot
                    val wiring = wirings.of(state.worktree)
                    val kept = planned.analyses?.takeIf { written != null && planned.wiring === wiring }
                    val only = kept?.let { scheduler.reading(Target(state.worktree, state.relPath, snapshot.content), written.orEmpty()) }
                    if (only != null && only.isEmpty()) {
                        continue
                    }
                    if (!counted) {
                        Span.current()?.count(PLANNED)
                        counted = true
                    }
                    val started =
                        if (only ==
                            null
                        ) {
                            started(state, snapshot.content)
                        } else {
                            kept - only.toSet() + started(state, snapshot.content, only)
                        }
                    session.turn.withLock { take(state, snapshot, Snapshot(snapshot.content, wiring, started, roster)) }
                }
            } finally {
                planning.release()
            }
        } finally {
            session.planning.release()
        }
    }

    private fun take(state: FileState, snapshot: Snapshot, planned: Snapshot) {
        if (!snapshot.planned && snapshot.wiring === planned.wiring) {
            snapshot.plan(planned.analyses)
        } else if (snapshot.planned && planned.agrees(snapshot)) {
            snapshot.stands(planned.wiring)
        } else {
            if (state.baseline === snapshot) {
                state.baseline = planned
            }
            if (state.current === snapshot) {
                state.current = planned
            }
        }
    }

    private fun refreshLater(session: Session, state: FileState) {
        val disk = readSource(state.worktree.root.resolve(state.relPath))
        if (disk == null) {
            state.current = null
            return
        }
        val before = state.baseline
        if (before != null && before.content == disk) {
            state.current = before
            return
        }
        if (state.current?.content != disk) {
            state.current = Snapshot(disk, wirings.of(state.worktree), null, roster)
        }
        later(session, state)
    }

    private fun baselineLater(session: Session, state: FileState, content: String?, known: Boolean) {
        if (!state.baselineKnown) {
            state.baseline = content?.takeIf { known }?.let { Snapshot(it, wirings.of(state.worktree), null, roster) }
            state.untraced = !known
            state.baselineKnown = true
            later(session, state)
        }
    }

    private fun state(session: Session, file: Path): FileState? {
        val (worktree, relPath) = worktrees.find(file) ?: return null
        checkout(session, worktree)
        return session.files.getOrPut(worktree.root.resolve(relPath)) { FileState(worktree, relPath, session.id) }
    }

    private fun told(state: FileState, finding: Finding): Told =
        Told(
            state.relPath,
            state.worktree.root.resolve(state.relPath),
            finding,
            (state.current?.reading(finding.analyzer, AT_ONCE) as? Reading.Findings)?.doubt,
        )
}

internal val SETTLE: Duration = Duration.ofSeconds(2)

internal const val RETRIES = 3

internal val RETRY_LIMIT: Duration = Duration.ofMinutes(5)

private const val AFTER_COMMAND = "tree state after a shell command µs"

private class Batch {
    val span = Span()
    val left = AtomicInteger()
}

private class Planned(
    val snapshot: Snapshot,
    val analyses: Map<String, CompletableFuture<Analysis>>?,
    val wiring: Wiring?,
)

private const val PLANNED = "planned"

private val ENDS = setOf(Moment.STOP, Moment.SUBAGENT_STOP)

private const val UNPLANNED = "plan"

private val DURING = setOf(Moment.BEFORE_TOOL, Moment.AFTER_TOOL, Moment.PROMPT)
