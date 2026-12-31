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
import com.toasttab.entangler.session.Checkout
import com.toasttab.entangler.session.Claims
import com.toasttab.entangler.session.FileState
import com.toasttab.entangler.session.Ownership
import com.toasttab.entangler.session.SOME_SUBAGENT
import com.toasttab.entangler.session.Session
import com.toasttab.entangler.workspace.Repo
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
    fun `credits the last subagent command to start until processing a scan begun after it ended`() {
        session.running += "a"
        ownership.began(session, listOf(checkout), "a", BEGAN)
        val during = ownership.commander(session, checkout)
        ownership.ended(session, listOf(checkout), "a", BEGAN.plusSeconds(5), Duration.ofSeconds(5))
        checkout.lookStarted = Duration.ofSeconds(4)
        val early = ownership.commander(session, checkout)
        checkout.lookStarted = Duration.ofSeconds(6)

        val late = ownership.commander(session, checkout)

        assertThat(listOf(during, early, late)).containsExactly("a", "a", "a").inOrder()
        assertThat(ownership.commander(session, checkout)).isNull()
    }

    @Test
    fun `ignores commands from stopped subagents when assigning changes`() {
        ownership.began(session, listOf(checkout), "a", BEGAN)

        assertThat(ownership.commander(session, checkout)).isNull()
    }

    @Test
    fun `without a subagent command, assigns new files written during a main agent command to the main agent`() {
        session.running += "a"
        ownership.began(session, listOf(checkout), null, BEGAN)
        ownership.ended(session, listOf(checkout), null, BEGAN.plusSeconds(10), Duration.ofSeconds(10))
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
        val file = tree.root.resolve("A.kt")
        val asked = AtomicBoolean()
        val other = AtomicReference<Thread>()
        val taken = AtomicBoolean()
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

        assertThat(listOf(mine, taken.get())).containsExactly(true, false).inOrder()
    }
}
