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
import com.toasttab.entangler.session.FileState
import com.toasttab.entangler.session.Ledger
import com.toasttab.entangler.session.Mark
import com.toasttab.entangler.session.Once
import com.toasttab.entangler.session.Snapshot
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant

private val bare = Wiring(emptyList(), emptyList(), builtIn, { "" }) { Instant.EPOCH }
private val place = Worktree(Path.of("/repo"), Repo(Path.of("/repo"), Unwatched))

private fun holding(content: String?): FileState =
    FileState(place, "app/src/A.kt", "s").also { state -> state.current = content?.let { Snapshot(it, bare, emptyMap(), builtIn) } }

class LedgerTest {
    @Test
    fun `marks only the first report of an item and kind per agent`() {
        val ledger = Ledger()

        val told = listOf(ledger.first(null, Once.UNCONFIGURED, "not allowed"), ledger.first(null, Once.UNCONFIGURED, "not allowed"))

        assertThat(told).containsExactly(true, false).inOrder()
        assertThat(ledger.said(null, Once.UNCONFIGURED, "not allowed")).isTrue()
    }

    @Test
    fun `tracks reports independently by item and kind`() {
        val ledger = Ledger()
        ledger.first(null, Once.UNCHECKED, "lint|app|ListsFiles")

        assertThat(ledger.said(null, Once.REVIEWED, "lint|app|ListsFiles")).isFalse()
        assertThat(ledger.first(null, Once.UNCHECKED, "lint|lib|ListsFiles")).isTrue()
    }

    @Test
    fun `tracks reports per agent in a session and forgets a subagent's reports when it stops`() {
        val ledger = Ledger()
        ledger.first("a", Once.UNCONFIGURED, "not allowed")
        ledger.first("b", Once.UNCONFIGURED, "not allowed")
        val own = ledger.said(null, Once.UNCONFIGURED, "not allowed")

        ledger.forget("a")
        ledger.forget("b", Once.UNCONFIGURED, "other")

        assertThat(own).isFalse()
        assertThat(ledger.first(null, Once.UNCONFIGURED, "not allowed")).isTrue()
        assertThat(ledger.said("a", Once.UNCONFIGURED, "not allowed")).isFalse()
        assertThat(ledger.said("b", Once.UNCONFIGURED, "not allowed")).isTrue()
    }

    @Test
    fun `a report applies only while the file content stays the same`() {
        val state = holding("class A\n")
        state.mark(Mark.UNANALYZED)
        val same = state.marked(Mark.UNANALYZED)
        state.current = Snapshot("class A // more\n", bare, emptyMap(), builtIn)

        assertThat(same).isTrue()
        assertThat(state.marked(Mark.UNANALYZED)).isFalse()
        assertThat(state.marked(Mark.UNFINISHED)).isFalse()
        assertThat(state.at(Mark.UNANALYZED)).isEqualTo("class A\n")
    }

    @Test
    fun `missing content counts as already marked without storing anything`() {
        val state = holding(null)

        assertThat(state.marked(Mark.SPARED)).isTrue()
        assertThat(state.at(Mark.SPARED)).isNull()
    }

    @Test
    fun `clearing marks lets the file be reported again`() {
        val state = holding("class A\n")
        state.mark(Mark.UNFINISHED)

        state.unmark()

        assertThat(state.marked(Mark.UNFINISHED)).isFalse()
        assertThat(state.at(Mark.UNFINISHED)).isNull()
    }
}
