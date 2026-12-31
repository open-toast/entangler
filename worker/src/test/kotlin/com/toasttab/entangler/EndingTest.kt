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
import com.toasttab.entangler.session.AtEnd
import com.toasttab.entangler.session.Unanalyzed
import com.toasttab.entangler.session.Why
import com.toasttab.entangler.session.conclude
import org.junit.jupiter.api.Test

private val failed = Unanalyzed(listOf("detekt"), "the tool could not run", unsettled = false, why = Why.FAILED, builders = emptyList())
private val rebuilt =
    Unanalyzed(listOf("detekt"), "a build was rewriting the classes", unsettled = true, why = Why.FAILED, builders = emptyList())

private fun file(
    name: String,
    holding: Boolean = false,
    waiting: Boolean = false,
    gone: Boolean = false,
    unanalyzed: Unanalyzed? = null,
    retrying: Boolean = false,
    told: Boolean = false,
) =
    AtEnd(name, holding, waiting, gone, unanalyzed, retrying, told)

class EndingTest {
    @Test
    fun `blocks turn end for findings and pending syncs, preserving file order within each group`() {
        val ending =
            conclude(listOf(file("A", holding = true), file("B"), file("C", waiting = true), file("D", holding = true)), emptyList()) { false }

        assertThat(ending.holding).containsExactly("A", "D").inOrder()
        assertThat(ending.waiting).containsExactly("C")
        assertThat(ending.untold).isEmpty()
        assertThat(ending.undone).isEmpty()
        assertThat(ending.passed).isEqualTo(0)
    }

    @Test
    fun `reports an unanalyzed file once per version but counts it every time`() {
        val ending = conclude(listOf(file("A", unanalyzed = failed), file("B", unanalyzed = failed, told = true)), emptyList()) { false }

        assertThat(ending.untold).containsExactly("A" to failed)
        assertThat(ending.unanalyzed).isEqualTo(2)
    }

    @Test
    fun `files with findings are neither listed nor counted as unanalyzed`() {
        val ending = conclude(listOf(file("A", holding = true, unanalyzed = failed)), emptyList()) { false }

        assertThat(ending.untold).isEmpty()
        assertThat(ending.unanalyzed).isEqualTo(0)
    }

    @Test
    fun `lists a file as unfinished during rebuild retries and reports it only after giving up`() {
        val planned = conclude(listOf(file("A", unanalyzed = rebuilt, retrying = true)), emptyList()) { false }
        val given = conclude(listOf(file("A", unanalyzed = rebuilt)), emptyList()) { false }

        assertThat(planned.untold).isEmpty()
        assertThat(planned.undone).containsExactly("A")
        assertThat(given.untold).containsExactly("A" to rebuilt)
        assertThat(given.late).isEmpty()
    }

    @Test
    fun `skips a previously listed unsettled file but reports a failed analysis`() {
        val ending = conclude(listOf(file("A", unanalyzed = rebuilt), file("B", unanalyzed = failed)), emptyList()) { true }

        assertThat(ending.untold).containsExactly("B" to failed)
        assertThat(ending.undone).isEmpty()
    }

    @Test
    fun `lists an unfinished file once and skips it at later turn ends while unchanged`() {
        val first = conclude(listOf(file("A"), file("B")), listOf("A", "B", "A")) { false }
        val later = conclude(listOf(file("A"), file("B")), listOf("A", "B")) { it == "A" }

        assertThat(first.late).containsExactly("A", "B").inOrder()
        assertThat(first.undone).containsExactly("A", "B").inOrder()
        assertThat(first.passed).isEqualTo(0)
        assertThat(later.undone).containsExactly("B")
        assertThat(later.passed).isEqualTo(1)
    }

    @Test
    fun `omits missing and already blocking files from both the unfinished list and skip count`() {
        val files = listOf(file("A", holding = true), file("B", waiting = true), file("C", gone = true), file("D"))

        val ending = conclude(files, listOf("A", "B", "C", "D")) { it != "D" }

        assertThat(ending.late).containsExactly("A", "B", "C", "D").inOrder()
        assertThat(ending.undone).containsExactly("D")
        assertThat(ending.passed).isEqualTo(0)
    }

    @Test
    fun `lists unfinished files even if the turn no longer owns them`() {
        val ending = conclude(emptyList<AtEnd<String>>(), listOf("A")) { false }

        assertThat(ending.undone).containsExactly("A")
    }
}
