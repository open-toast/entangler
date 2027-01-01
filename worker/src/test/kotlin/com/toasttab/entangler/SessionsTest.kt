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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.session.AT_ONCE
import com.toasttab.entangler.session.Checkout
import com.toasttab.entangler.session.Claim
import com.toasttab.entangler.session.FileState
import com.toasttab.entangler.session.Mark
import com.toasttab.entangler.session.Reading
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.session.Shells
import com.toasttab.entangler.session.Snapshot
import com.toasttab.entangler.session.await
import com.toasttab.entangler.session.introduced
import com.toasttab.entangler.session.keys
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

private const val BEFORE = "fun a() = 1\nfun b() = 2\n"
private val magic = Finding("detekt", "MagicNumber", "magic", 2, 11)

private val edited = Path.of("/repo/app/src/A.kt")
private val missing = Finding("kotlin", "NO_VALUE_FOR_PARAMETER", "No value passed for parameter 'b'.", 2, 1)
private val unwired = Wiring(SPANS, emptyList(), emptyList(), builtIn, { "" }) { Instant.EPOCH }
private val soon = Duration.ofDays(1)
private val START = Instant.parse("2026-01-01T00:00:00Z")
private val IDLE = Duration.ofMinutes(20)
private val checkout = Worktree(SPANS, Path.of("/repo"), Repo(Path.of("/repo"), Unwatched))

private fun uncompiled(formatter: Outcome) =
    Snapshot(
        BEFORE,
        unwired,
        mapOf(
            "detekt-tr" to finished(Outcome.DEGRADED, listOf(missing)),
            "spotless" to finished(formatter, emptyList())
        ),
        builtIn
    )

private fun finished(outcome: Outcome, errors: List<Finding>) =
    CompletableFuture.completedFuture(Analysis(Verdict(outcome, emptyList(), errors = errors), Duration.ZERO, false))

class SessionsTest {
    private var now = Duration.ZERO
    private var time = START
    private val clock = InstantSource { time }
    private val released = mutableListOf<String>()
    private val deadlines = FakeDeadlines()

    private fun sessions(): Sessions =
        Sessions(Duration.ofHours(1), IDLE, { now }, clock, Never) {
            released += it
            2
        }

    private fun changed(id: String): FileState {
        val state = FileState(checkout, "app/src/A.kt", id)
        state.baseline = Snapshot(BEFORE, unwired, emptyMap(), builtIn)
        state.baselineKnown = true
        state.current = Snapshot("$BEFORE\n", unwired, emptyMap(), builtIn)
        state.edited = true
        state.delivered += "told"
        return state
    }

    @Test
    fun `after the idle timeout a session releases file state but remembers reported findings`() {
        val sessions = sessions()
        val session = sessions.get("s")
        val state = changed("s")
        session.files[edited] = state
        session.files[edited.resolveSibling("Proposed.kt")] = FileState(checkout, "app/src/Proposed.kt", "s")

        now += IDLE - Duration.ofSeconds(1)
        val early = sessions.rest()
        now += Duration.ofSeconds(2)
        val rested = sessions.rest()
        val again = sessions.rest()

        assertThat(listOf(early, rested, again)).containsExactly(0, 1, 0).inOrder()
        assertThat(session.resting).isTrue()
        assertThat(session.files.keys).containsExactly(edited)
        assertThat(listOf(state.baseline, state.current)).containsExactly(null, null)
        assertThat(state.baselineKnown).isFalse()
        assertThat(state.edited).isTrue()
        assertThat(state.delivered).containsExactly("told")
        assertThat(released).containsExactly("s")
        assertThat(sessions.resting).isEqualTo(1)
        assertThat(sessions.rested).isEqualTo(1 to 2)
        assertThat(sessions.size).isEqualTo(1)
    }

    @Test
    fun `idle sessions drop checkout scans while sessions with recent events stay active`() {
        val sessions = sessions()
        val session = sessions.get("s")
        val there = Checkout(checkout, START)
        there.looked = true
        there.survey = CompletableFuture()
        session.checkouts[checkout.root] = there
        now += IDLE + Duration.ofSeconds(1)
        val awake = sessions.get("awake")

        sessions.rest()

        assertThat(there.looked).isFalse()
        assertThat(there.survey).isNull()
        assertThat(awake.resting).isFalse()
        assertThat(sessions.resting).isEqualTo(1)
    }

    @Test
    fun `a session is active if its last event falls within the interval or on its boundary`() {
        val sessions = sessions()
        sessions.get("old")
        time += Duration.ofMinutes(10)
        sessions.get("new")

        assertThat(sessions.active(Duration.ofMinutes(10))).isEqualTo(2)
        assertThat(sessions.active(Duration.ofMinutes(10) - Duration.ofMillis(1))).isEqualTo(1)
        assertThat(sessions.active(Duration.ZERO)).isEqualTo(1)
    }

    @Test
    fun `each event resets the idle timeout`() {
        val sessions = sessions()
        sessions.get("early")
        now += IDLE - Duration.ofSeconds(1)
        sessions.get("late")
        now += Duration.ofSeconds(2)

        sessions.rest()

        assertThat(released).containsExactly("early")
    }

    @Test
    fun `a session automatically rests after the idle timeout following its last event`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, deadlines::now, clock, deadlines) { 0 }
        val early = sessions.get("early")
        deadlines.pass(IDLE - Duration.ofSeconds(1))
        val late = sessions.get("late")

        deadlines.pass(Duration.ofSeconds(1))
        val first = listOf(early.resting, late.resting)
        deadlines.pass(IDLE)

        assertThat(first).containsExactly(true, false).inOrder()
        assertThat(late.resting).isTrue()
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    fun `an event in progress delays session rest by one idle interval`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, deadlines::now, clock, deadlines) { 0 }
        val session = sessions.get("s")

        session.turn.lock()
        deadlines.pass(IDLE)
        val during = session.resting
        session.turn.unlock()
        deadlines.pass(IDLE)

        assertThat(during).isFalse()
        assertThat(session.resting).isTrue()
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    fun `each session event resets the idle timeout`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, deadlines::now, clock, deadlines) { 0 }
        val session = sessions.get("s")
        repeat(3) {
            deadlines.pass(IDLE - Duration.ofSeconds(1))
            sessions.get("s")
        }
        val waiting = deadlines.size
        deadlines.pass(IDLE - Duration.ofSeconds(1))
        val early = session.resting

        deadlines.pass(Duration.ofSeconds(1))

        assertThat(waiting).isEqualTo(1)
        assertThat(early).isFalse()
        assertThat(session.resting).isTrue()
    }

    @Test
    fun `forgetting a session cancels its pending deadline`() {
        val sessions = Sessions(Duration.ofMinutes(5), IDLE, deadlines::now, clock, deadlines) { 0 }
        sessions.get("s")

        deadlines.pass(Duration.ofMinutes(6))
        val left = sessions.size

        assertThat(left).isEqualTo(0)
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    fun `a session stays active while handling an event`() {
        val sessions = sessions()
        val session = sessions.get("s")
        val handling = CountDownLatch(1)
        val handled = CountDownLatch(1)
        val event =
            thread {
                session.turn.withLock {
                    handling.countDown()
                    handled.await()
                }
            }
        handling.await()
        now += IDLE + Duration.ofSeconds(1)

        val during = sessions.rest()
        handled.countDown()
        event.join()
        val after = sessions.rest()

        assertThat(listOf(during, after)).containsExactly(0, 1).inOrder()
    }

    @Test
    fun `an active session keeps ownership of files it edited`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, ::monotonic, clock, Never) { 0 }
        val editor = sessions.get("editor")
        val other = sessions.get("other")

        sessions.claims.edits(editor, edited)

        assertThat(sessions.claims.editedByAnother(other, edited)).isTrue()
        assertThat(sessions.claims.editedByAnother(editor, edited)).isFalse()
    }

    @Test
    fun `releases edited files once the session goes idle`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, ::monotonic, clock, Never) { 0 }
        val editor = sessions.get("editor")
        val other = sessions.get("other")
        sessions.claims.edits(editor, edited)

        time += Duration.ofMinutes(6)

        assertThat(sessions.claims.editedByAnother(other, edited)).isFalse()
    }

    @Test
    fun `releases a file when its editing session expires even if no session asks about it again`() {
        val sessions = sessions()
        sessions.claims.edits(sessions.get("editor"), edited)

        now += Duration.ofHours(2)

        assertThat(sessions.size).isEqualTo(0)
        assertThat(sessions.claims.editedByAnother(sessions.get("other"), edited)).isFalse()
    }

    @Test
    fun `the only session running a shell command during an edit owns it regardless of who finds it`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, ::monotonic, clock, Never) { 0 }
        val finder = sessions.get("finder")
        val doer = sessions.get("doer")
        doer.shells.getOrPut(checkout.root, ::Shells).run {
            began(START)
            ended(START.plusSeconds(10))
        }
        finder.shells.getOrPut(checkout.root, ::Shells).run {
            began(START.plusSeconds(20))
            ended(START.plusSeconds(30))
        }

        val found = sessions.claims.takes(finder, checkout.root, edited, START.plusSeconds(5))

        assertThat(found).isEqualTo(Claim.OTHERS)
        assertThat(sessions.claims.heldByAnother(finder, edited)).isTrue()
        assertThat(sessions.claims.takes(doer, checkout.root, edited, START.plusSeconds(5))).isEqualTo(Claim.MINE)
        assertThat(sessions.claims.takes(finder, checkout.root, edited, START.plusSeconds(25))).isEqualTo(Claim.MINE)
        assertThat(sessions.claims.heldByAnother(doer, edited)).isTrue()
    }

    @Test
    fun `neither session owns an edit made while both or neither ran commands in the checkout`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, ::monotonic, clock, Never) { 0 }
        val first = sessions.get("first")
        val second = sessions.get("second")
        listOf(first, second).forEach { it.scopes.add(null, checkout.root) }
        first.shells.getOrPut(checkout.root, ::Shells).began(START.plusSeconds(20))
        second.shells.getOrPut(checkout.root, ::Shells).began(START.plusSeconds(20))

        val unheld = sessions.claims.takes(first, checkout.root, edited, START)

        assertThat(unheld).isEqualTo(Claim.SHARED)
        assertThat(sessions.claims.takes(second, checkout.root, edited, START.plusSeconds(1))).isEqualTo(Claim.SHARED)
        assertThat(sessions.claims.takes(second, checkout.root, edited, START.plusSeconds(25))).isEqualTo(Claim.SHARED)
        assertThat(sessions.claims.takes(first, checkout.root, edited, START.plusSeconds(25))).isEqualTo(Claim.SHARED)
        assertThat(sessions.claims.heldByAnother(first, edited)).isFalse()
        assertThat(sessions.claims.heldByAnother(second, edited)).isFalse()
    }

    @Test
    fun `an edit during two sessions' commands stays with its editor and cannot be claimed by a third`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, ::monotonic, clock, Never) { 0 }
        val first = sessions.get("first")
        val second = sessions.get("second")
        val third = sessions.get("third")
        first.shells.getOrPut(checkout.root, ::Shells).began(START)
        second.shells.getOrPut(checkout.root, ::Shells).began(START)
        third.shells.getOrPut(checkout.root, ::Shells).run {
            began(START.minusSeconds(20))
            ended(START.minusSeconds(10))
        }

        val outside = sessions.claims.takes(third, checkout.root, edited, START.plusSeconds(1))
        sessions.claims.edits(first, edited)

        assertThat(outside).isEqualTo(Claim.OTHERS)
        assertThat(sessions.claims.takes(first, checkout.root, edited, START.plusSeconds(1))).isEqualTo(Claim.MINE)
        assertThat(sessions.claims.takes(second, checkout.root, edited, START.plusSeconds(1))).isEqualTo(Claim.OTHERS)
    }

    @Test
    fun `the session that finds an edit made outside commands owns it once the other session goes idle`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, ::monotonic, clock, Never) { 0 }
        sessions.get("first").shells.getOrPut(checkout.root, ::Shells).began(START)

        time += Duration.ofMinutes(6)
        val second = sessions.get("second")
        second.shells.getOrPut(checkout.root, ::Shells).began(START)
        second.scopes.add(null, checkout.root)

        assertThat(sessions.claims.takes(second, checkout.root, edited, null)).isEqualTo(Claim.MINE)
    }

    @Test
    fun `the session that finds the edit takes ownership once the previous owner goes idle`() {
        val sessions = Sessions(Duration.ofHours(1), IDLE, ::monotonic, clock, Never) { 0 }
        val first = sessions.get("first")
        val second = sessions.get("second")
        listOf(first, second).forEach { it.scopes.add(null, checkout.root) }
        sessions.claims.takes(first, checkout.root, edited, START)

        time += Duration.ofMinutes(6)
        sessions.get("second")

        assertThat(sessions.claims.takes(second, checkout.root, edited, START.plusSeconds(1))).isEqualTo(Claim.MINE)
        assertThat(sessions.claims.heldByAnother(first, edited)).isTrue()
    }

    @Test
    fun `turn end closes a command with no end event and a late end event extends its span`() {
        val shells = Shells()
        shells.began(START)
        shells.began(START.plusSeconds(1))
        shells.ended(START.plusSeconds(2))
        val running = shells.covers(START.plusSeconds(60))

        shells.rested(START.plusSeconds(10))
        val rested = shells.covers(START.plusSeconds(60))
        shells.ended(START.plusSeconds(90))

        assertThat(running).isTrue()
        assertThat(rested).isFalse()
        assertThat(shells.covers(START.plusSeconds(60))).isTrue()
        assertThat(shells.covers(START.minusSeconds(1))).isFalse()
    }

    @Test
    fun `merges the session's oldest command spans into one`() {
        val shells = Shells()
        repeat(100) {
            shells.began(START.plusSeconds(10L * it))
            shells.ended(START.plusSeconds(10L * it + 1))
        }

        assertThat(shells.covers(START.plusSeconds(5))).isTrue()
        assertThat(shells.covers(START.plusSeconds(995))).isFalse()
        assertThat(shells.covers(START.plusSeconds(990))).isTrue()
    }

    @Test
    fun `analyses agree only if their compiler errors match`() {
        val one = uncompiled(Outcome.OK)
        val same = uncompiled(Outcome.OK)
        val elsewhere = finished(Outcome.DEGRADED, listOf(missing.copy(line = 3)))
        val other = Snapshot(BEFORE, unwired, mapOf("detekt-tr" to elsewhere, "spotless" to finished(Outcome.OK, emptyList())), builtIn)

        assertThat(one.agrees(same)).isTrue()
        assertThat(one.agrees(other)).isFalse()
    }

    @Test
    fun `analyses agree only if their failure messages match`() {
        val said = { note: String ->
            val failed = CompletableFuture.completedFuture(Analysis(Verdict(Outcome.FAILED, emptyList(), note), Duration.ZERO, false))
            Snapshot(BEFORE, unwired, mapOf("detekt" to failed), builtIn)
        }

        assertThat(said("no lint model").agrees(said("no lint model"))).isTrue()
        assertThat(said("no lint model").agrees(said("the build is not synced"))).isFalse()
    }

    @Test
    fun `analyses must agree on whole-file reporting to match`() {
        val reporting = { whole: Boolean ->
            val ended = CompletableFuture.completedFuture(Analysis(Verdict(Outcome.OK, listOf(magic), whole = whole), Duration.ZERO, false))
            Snapshot(BEFORE, unwired, mapOf("spotless" to ended), builtIn)
        }

        assertThat(reporting(true).agrees(reporting(true))).isTrue()
        assertThat(reporting(true).agrees(reporting(false))).isFalse()
    }

    @Test
    fun `moving a finding does not count as introducing it`() {
        val moved = magic.copy(line = 4)

        assertThat(introduced(listOf(moved), "\n\n$BEFORE", listOf(magic), BEFORE)).isEmpty()
    }

    @Test
    fun `a finding on a changed line counts as new`() {
        val after = "fun a() = 1\nfun b() = 3\n"

        assertThat(introduced(listOf(magic), after, listOf(magic), BEFORE)).containsExactly(magic)
    }

    @Test
    fun `only the extra copy of an existing finding counts as new`() {
        val after = "${BEFORE}fun b() = 2\n"
        val copy = magic.copy(line = 3)

        assertThat(introduced(listOf(magic, copy), after, listOf(magic), BEFORE)).containsExactly(copy)
    }

    @Test
    fun `counts only the third copy of a finding as new if the file already had two`() {
        val before = "${BEFORE}fun b() = 2\n"
        val after = "${before}fun b() = 2\n"
        val second = magic.copy(line = 3)
        val third = magic.copy(line = 4)

        assertThat(introduced(listOf(magic, second, third), after, listOf(magic, second), before)).containsExactly(third)
    }

    @Test
    fun `waits to plan a snapshot until it has analyses`() {
        val snapshot = Snapshot(BEFORE, unwired, null, builtIn)
        val before = snapshot.planned

        snapshot.plan(emptyMap())

        assertThat(before).isFalse()
        assertThat(snapshot.planned).isTrue()
        assertThat(Snapshot(BEFORE, unwired, emptyMap(), builtIn).planned).isTrue()
    }

    @Test
    fun `withholds findings and compiler errors until the formatter the analyzer depends on finishes`() {
        val waiting =
            Snapshot(
                BEFORE,
                unwired,
                mapOf(
                    "detekt" to CompletableFuture.completedFuture(Analysis(Verdict(Outcome.OK, listOf(magic)), Duration.ZERO, false)),
                    "detekt-tr" to finished(Outcome.DEGRADED, listOf(missing)),
                    "spotless" to CompletableFuture(),
                ),
                builtIn,
            )

        assertThat(waiting.reading("detekt", AT_ONCE)).isEqualTo(Reading.Pending)
        assertThat(waiting.introduced("detekt-tr", null, AT_ONCE, true)).isEqualTo(Reading.Pending)
    }

    @Test
    fun `restores which one-time messages the agent saw for a file if the reply goes unread`() {
        val state = changed("s")
        val planning = CompletableFuture<Unit>()
        val running = CompletableFuture<Analysis>()
        val lacked = listOf(Unbuilt("lib", "debug test fixtures", emptyList(), ":lib:compileDebugTestFixturesKotlin", ""))
        state.current = Snapshot("$BEFORE\n", unwired, mapOf("detekt" to running), builtIn)
        state.mark(Mark.UNANALYZED)
        state.unfinished()
        state.upkeep = planning
        state.unfinished()
        state.lacking = lacked
        state.unplaced += "told"
        val noted = state.noted()
        state.unmark()
        state.lacking = emptyList()
        state.unplaced.clear()
        val forgotten = listOf(state.marked(Mark.UNANALYZED), state.passable(), state.unplanned())

        state.renote(noted)
        val planned = state.unplanned()
        val slow = state.passable()
        planning.complete(Unit)

        assertThat(forgotten).containsExactly(false, false, false)
        assertThat(state.marked(Mark.UNANALYZED)).isTrue()
        assertThat(listOf(planned, slow)).containsExactly(true, true)
        assertThat(listOf(state.unplanned(), state.passable())).containsExactly(false, true)
        assertThat(state.lacking).isEqualTo(lacked)
        assertThat(state.unplaced).containsExactly("told")
    }

    @Test
    fun `an unread reply undoes the first turn-end report of unfinished planning`() {
        val state = changed("s")
        state.current = Snapshot("$BEFORE\n", unwired, mapOf("detekt" to CompletableFuture()), builtIn)
        state.unfinished()
        val noted = state.noted()
        state.upkeep = CompletableFuture()
        state.unfinished()
        val slow = state.passable()

        state.renote(noted)

        assertThat(slow).isTrue()
        assertThat(state.passable()).isFalse()
    }

    @Test
    fun `only treats planning as unfinished since turn end while it still runs on unchanged content`() {
        val state = changed("s")
        val planning = CompletableFuture<Unit>()
        state.unfinished()
        val done = state.unplanned()
        state.upkeep = planning
        state.unfinished()
        val under = state.unplanned()
        state.current = Snapshot("$BEFORE\n\n", unwired, emptyMap(), builtIn)
        val changed = state.unplanned()
        state.current = null
        state.unfinished()

        assertThat(listOf(done, under, changed, state.unplanned())).containsExactly(false, true, false, false).inOrder()
    }

    @Test
    fun `counts compiler errors as new if the formatter handled the new file`() {
        val reading = uncompiled(Outcome.OK).introduced("detekt-tr", null, { await(it, soon, ::monotonic) }, true)

        assertThat((reading as Reading.Findings).list).containsExactly(missing)
    }

    @Test
    fun `treats compiler errors as unreliable if formatting failed`() {
        val reading = uncompiled(Outcome.FAILED).introduced("detekt-tr", null, { await(it, soon, ::monotonic) }, true)

        assertThat(reading).isInstanceOf(Reading.Unreliable::class.java)
    }

    @Test
    fun `a new file has no baseline`() {
        assertThat(introduced(listOf(magic), BEFORE, emptyList(), null)).containsExactly(magic)
    }

    @Test
    fun `different messages on the same line get distinct finding keys`() {
        val first = Finding("detekt", "UndocumentedPublicProperty", "The property A is missing documentation.", 1, 19)
        val second = first.copy(message = "The property B is missing documentation.", column = 22)

        assertThat(keys("detekt", listOf(first, second), listOf("enum class Mode { A, B }")).toSet().size).isEqualTo(2)
    }

    @Test
    fun `identical findings on identical lines get separate keys`() {
        val lines = listOf("val x = 5", "val x = 5")

        assertThat(keys("detekt", listOf(magic.copy(line = 1), magic.copy(line = 2)), lines).toSet().size).isEqualTo(2)
    }
}
