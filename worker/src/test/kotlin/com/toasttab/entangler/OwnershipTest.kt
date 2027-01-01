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
import com.toasttab.entangler.session.Checkout
import com.toasttab.entangler.session.Claim
import com.toasttab.entangler.session.Claims
import com.toasttab.entangler.session.FileState
import com.toasttab.entangler.session.Ownership
import com.toasttab.entangler.session.SOME_SUBAGENT
import com.toasttab.entangler.session.Session
import com.toasttab.entangler.session.Snapshot
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private val BEGAN = Instant.parse("2026-01-01T00:00:00Z")
private val tree = Worktree(Path.of("/repo"), Repo(Path.of("/repo"), Unwatched))

class OwnershipTest {
    private val session = Session("s")
    private val ownership = Ownership(Claims({ BEGAN }) { listOf(session) })
    private val checkout = Checkout(tree, BEGAN).also { session.checkouts[tree.root] = it }

    init {
        listOf(null, "a", "b").forEach { session.scopes.add(it, tree.root) }
    }

    private fun file(name: String, changed: Boolean, owner: String?): FileState {
        val state = FileState(tree, name, "s")
        state.edited = changed
        state.owner = owner
        session.files[tree.root.resolve(name)] = state
        return state
    }

    @Test
    fun `assigns an unknown subagent's change to the only running subagent or to neither when two run`() {
        val state = file("A.kt", changed = true, owner = SOME_SUBAGENT)
        session.running += "a"
        val alone = ownership.mine(session, "a")
        val own = ownership.mine(session, null)
        session.running += "b"

        assertThat(alone).containsExactly(state)
        assertThat(own).isEmpty()
        assertThat(ownership.mine(session, "a") + ownership.mine(session, "b")).isEmpty()
    }

    @Test
    fun `unchanged files have no owner`() {
        file("A.kt", changed = false, owner = null)

        assertThat(ownership.mine(session, null)).isEmpty()
    }

    @Test
    fun `main agent gets files marked untold on subagent exit and unassigned files on the last exit`() {
        val known = file("A.kt", changed = true, owner = "a")
        known.delivered += "told"
        val unknown = file("B.kt", changed = true, owner = SOME_SUBAGENT)
        session.running += listOf("a", "b")

        ownership.release(session, "a")
        val between = unknown.owner
        ownership.release(session, "b")

        assertThat(ownership.mine(session, null)).containsExactly(known, unknown)
        assertThat(known.delivered).isEmpty()
        assertThat(between).isEqualTo(SOME_SUBAGENT)
        assertThat(session.running).isEmpty()
    }

    @Test
    fun `stopping a subagent ends scan attribution to it and clears delivered and pending file notices`() {
        val state = file("A.kt", changed = true, owner = "a")
        val snapshot = Snapshot("", Wiring(emptyList(), emptyList(), builtIn, { "" }) { Instant.EPOCH }, emptyMap(), builtIn)
        snapshot.untold += Finding("detekt", "Marked", "says so", 1, 1) to "untold"
        snapshot.folded += "detekt"
        state.current = snapshot
        state.unplaced += "unplaced"
        session.running += "a"
        ownership.began(session, listOf(checkout), listOf(checkout), "a", BEGAN)

        ownership.release(session, "a")

        assertThat(checkout.commander).isNull()
        assertThat(state.unplaced).isEmpty()
        assertThat(snapshot.untold).isEmpty()
        assertThat(snapshot.folded).isEmpty()
    }

    @Test
    fun `stops counting a main agent's command as running for both the agent and session when it ends`() {
        ownership.began(session, listOf(checkout), listOf(checkout), null, BEGAN)
        ownership.ended(session, listOf(checkout), listOf(checkout), null, BEGAN.plusSeconds(5), Duration.ofSeconds(5))

        assertThat(session.shells.getValue(tree.root).covers(BEGAN.plusSeconds(3))).isTrue()
        assertThat(session.shells.getValue(tree.root).covers(BEGAN.plusSeconds(10))).isFalse()
        assertThat(session.commands.getValue("" to tree.root).covers(BEGAN.plusSeconds(10))).isFalse()
    }

    @Test
    fun `a prompt or Stop ends commands with no completion event`() {
        ownership.began(session, listOf(checkout), listOf(checkout), null, BEGAN)
        val running = session.shells.getValue(tree.root).covers(BEGAN.plusSeconds(10))

        ownership.rested(session, BEGAN.plusSeconds(5))

        assertThat(running).isTrue()
        assertThat(session.shells.getValue(tree.root).covers(BEGAN.plusSeconds(10))).isFalse()
        assertThat(session.commands.getValue("" to tree.root).covers(BEGAN.plusSeconds(10))).isFalse()
    }

    @Test
    fun `a subagent's command claims only the checkouts it may change`() {
        val free = Checkout(Worktree(Path.of("/free"), Repo(Path.of("/free"), Unwatched)), BEGAN)
        val taken = Checkout(Worktree(Path.of("/taken"), Repo(Path.of("/taken"), Unwatched)), BEGAN)
        listOf(free, taken).forEach { session.checkouts[it.worktree.root] = it }
        taken.commander = "b"

        ownership.began(session, listOf(checkout), listOf(checkout), "a", BEGAN)
        val began = listOf(checkout, free, taken).map { it.commander }
        ownership.ended(session, listOf(checkout), listOf(checkout), "a", BEGAN.plusSeconds(5), Duration.ofSeconds(5))

        assertThat(began).containsExactly("a", null, "b").inOrder()
        assertThat(listOf(checkout, free, taken).map { it.commandEnded }).containsExactly(Duration.ofSeconds(5), null, null).inOrder()
    }

    @Test
    fun `the last scan attributed to a subagent can start just as its command ends`() {
        session.running += "a"
        ownership.began(session, listOf(checkout), listOf(checkout), "a", BEGAN)
        ownership.ended(session, listOf(checkout), listOf(checkout), "a", BEGAN.plusSeconds(5), Duration.ofSeconds(5))
        checkout.lookStarted = Duration.ofSeconds(5)

        val first = ownership.commander(session, checkout)

        assertThat(first).isEqualTo("a")
        assertThat(ownership.commander(session, checkout)).isNull()
    }

    @Test
    fun `forgetting a session preserves other sessions' direct edits and scanned changes`() {
        val gone = Session("gone")
        val kept = Session("kept")
        val asking = Session("asking")
        listOf(gone, kept, asking).forEach {
            it.lastEvent = BEGAN
            it.scopes.add(null, tree.root)
        }
        val claims = Claims({ BEGAN }) { listOf(gone, kept, asking) }
        val root = tree.root
        claims.edits(gone, root.resolve("GoneEdited.kt"))
        claims.edits(kept, root.resolve("Edited.kt"))
        claims.takes(gone, root, root.resolve("GoneFound.kt"), null)
        claims.takes(kept, root, root.resolve("Found.kt"), null)

        claims.forget(gone)

        assertThat(claims.editedByAnother(asking, root.resolve("Edited.kt"))).isTrue()
        assertThat(claims.heldByAnother(asking, root.resolve("Found.kt"))).isTrue()
        assertThat(claims.heldByAnother(asking, root.resolve("GoneEdited.kt"))).isFalse()
        assertThat(claims.heldByAnother(asking, root.resolve("GoneFound.kt"))).isFalse()
    }

    @Test
    fun `a scan cannot claim a file another session edited directly`() {
        val editor = Session("editor")
        val finder = Session("finder")
        listOf(editor, finder).forEach { it.lastEvent = BEGAN }
        val claims = Claims({ BEGAN }) { listOf(editor, finder) }
        val file = tree.root.resolve("A.kt")
        claims.edits(editor, file)

        val taken = claims.takes(finder, tree.root, file, null)

        assertThat(taken).isEqualTo(Claim.OTHERS)
        assertThat(claims.takes(editor, tree.root, file, null)).isEqualTo(Claim.MINE)
    }

    @Test
    fun `a session keeps its files until the idle timeout since its last event expires`() {
        val owner = Session("owner")
        val other = Session("other")
        owner.lastEvent = BEGAN
        owner.scopes.add(null, tree.root)
        var now = BEGAN + Duration.ofMinutes(5)
        val claims = Claims({ now }) { listOf(owner, other) }
        val edited = tree.root.resolve("Edited.kt")
        val found = tree.root.resolve("Found.kt")
        claims.edits(owner, edited)
        claims.takes(owner, tree.root, found, null)

        val held = listOf(claims.editedByAnother(other, edited), claims.heldByAnother(other, found))
        now += Duration.ofMillis(1)

        assertThat(held).containsExactly(true, true)
        assertThat(listOf(claims.editedByAnother(other, edited), claims.heldByAnother(other, found))).containsExactly(false, false)
    }

    @Test
    fun `credits the last subagent command to start until processing a scan begun after it ended`() {
        session.running += "a"
        ownership.began(session, listOf(checkout), listOf(checkout), "a", BEGAN)
        val during = ownership.commander(session, checkout)
        ownership.ended(session, listOf(checkout), listOf(checkout), "a", BEGAN.plusSeconds(5), Duration.ofSeconds(5))
        checkout.lookStarted = Duration.ofSeconds(4)
        val early = ownership.commander(session, checkout)
        checkout.lookStarted = Duration.ofSeconds(6)

        val late = ownership.commander(session, checkout)

        assertThat(listOf(during, early, late)).containsExactly("a", "a", "a").inOrder()
        assertThat(ownership.commander(session, checkout)).isNull()
    }

    @Test
    fun `ignores commands from stopped subagents when assigning changes`() {
        ownership.began(session, listOf(checkout), listOf(checkout), "a", BEGAN)

        assertThat(ownership.commander(session, checkout)).isNull()
    }

    @Test
    fun `without a subagent command, assigns new files written during a main agent command to the main agent`() {
        session.running += "a"
        ownership.began(session, listOf(checkout), listOf(checkout), null, BEGAN)
        ownership.ended(session, listOf(checkout), listOf(checkout), null, BEGAN.plusSeconds(10), Duration.ofSeconds(10))
        val during = file("A.kt", changed = false, owner = null)
        val after = file("B.kt", changed = false, owner = null)
        val unstamped = file("C.kt", changed = false, owner = null)

        ownership.assign(session, during, null, BEGAN.plusSeconds(5))
        ownership.assign(session, after, null, BEGAN.plusSeconds(20))
        ownership.assign(session, unstamped, null, null)

        assertThat(listOf(during.owner, after.owner, unstamped.owner)).containsExactly(null, SOME_SUBAGENT, SOME_SUBAGENT).inOrder()
    }

    @Test
    fun `keeps the previous owner unless the scan identifies a subagent`() {
        session.running += listOf("a", "b")
        val kept = file("A.kt", changed = true, owner = "a")
        val given = file("B.kt", changed = true, owner = "a")

        ownership.assign(session, kept, null, null)
        ownership.assign(session, given, "b", null)

        assertThat(listOf(kept.owner, given.owner)).containsExactly("a", "b").inOrder()
    }

    @Test
    fun `assigns new files to the main agent when no subagent runs`() {
        val state = file("A.kt", changed = false, owner = "stale")

        ownership.assign(session, state, null, null)

        assertThat(state.owner).isNull()
    }

    @Test
    fun `only one of two racing sessions claims a file from an idle owner`() {
        val quiet = Session("quiet")
        val first = Session("first").also { it.lastEvent = BEGAN }
        val second = Session("second").also { it.lastEvent = BEGAN }
        listOf(quiet, first, second).forEach { it.scopes.add(null, tree.root) }
        val file = tree.root.resolve("A.kt")
        val asked = AtomicBoolean()
        val other = AtomicReference<Thread>()
        val taken = AtomicReference<Claim>()
        lateinit var claims: Claims
        val clock =
            InstantSource {
                if (asked.compareAndSet(false, true)) {
                    val looking = thread { taken.set(claims.takes(second, tree.root, file, null)) }
                    while (looking.state != Thread.State.BLOCKED && looking.state != Thread.State.TERMINATED) {
                        Thread.onSpinWait()
                    }
                    other.set(looking)
                }
                BEGAN
            }
        claims = Claims(clock) { listOf(quiet, first, second) }
        claims.takes(quiet, tree.root, file, null)

        val mine = claims.takes(first, tree.root, file, null)
        other.get().join()

        assertThat(listOf(mine, taken.get())).containsExactly(Claim.MINE, Claim.OTHERS).inOrder()
    }
}
