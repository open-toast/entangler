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
import com.toasttab.entangler.session.Reading
import com.toasttab.entangler.session.Snapshot
import com.toasttab.entangler.session.Why
import com.toasttab.entangler.session.unanalyzed
import com.toasttab.entangler.session.unmeasured
import com.toasttab.entangler.session.unplaced
import com.toasttab.entangler.session.unresolved
import com.toasttab.entangler.workspace.Wiring
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture

private const val TEXT = "fun a() = 1\nfun b() = 2\n"
private val plain = Finding("detekt", "MagicNumber", "magic", 2, 11)
private val typed = Finding("detekt-tr", "Ignored", "ignores what the call returns", 1, 1)
private val nowhere = Wiring(SPANS, emptyList(), emptyList(), builtIn, { "" }) { Instant.EPOCH }
private val resolving = { analyzer: String -> analyzer == "detekt-tr" }

private fun ended(
    outcome: Outcome,
    findings: List<Finding> = emptyList(),
    note: String? = null,
    unsettled: Boolean = false,
    tasks: List<String> = emptyList(),
) =
    CompletableFuture.completedFuture(Analysis(Verdict(outcome, findings, note, unsettled = unsettled, tasks = tasks), Duration.ZERO, false))

private val hardcoded = Finding("lint", "Hardcoded", "names a currency", 2, 1)
private val unresolvable = Finding("kotlin", "UNRESOLVED_REFERENCE", "Unresolved reference 'b'.", 2, 9)
private val fixtures = Unbuilt("lib", "debug test fixtures", emptyList(), ":lib:compileDebugTestFixturesKotlin", "")

private fun uncompiled(note: String, compiler: List<Finding> = emptyList(), unbuilt: List<Unbuilt> = emptyList(), unsettled: Boolean = false,) =
    CompletableFuture.completedFuture(
        Analysis(
            Verdict(Outcome.DEGRADED, emptyList(), note, unsettled = unsettled, unbuilt = unbuilt, compiler = compiler),
            Duration.ZERO,
            false
        )
    )

private fun snapshot(vararg analyses: Pair<String, CompletableFuture<Analysis>>) =
    Snapshot(TEXT, nowhere, mapOf(*analyses), builtIn)

class StandingTest {
    @Test
    fun `groups new unresolved findings by analyzer`() {
        val before = snapshot("detekt" to ended(Outcome.OK), "detekt-tr" to ended(Outcome.OK, listOf(typed)))
        val now = snapshot("detekt" to ended(Outcome.OK, listOf(plain)), "detekt-tr" to ended(Outcome.OK, listOf(typed)))

        val found = now.unresolved(before, alone = true, unsynced = false, resolves = resolving)

        assertThat(found).containsExactly("detekt", listOf(plain), "detekt-tr", emptyList<Finding>())
    }

    @Test
    fun `ignores findings from type-aware analyzers while the build is unsynced`() {
        val now = snapshot("detekt" to ended(Outcome.OK, listOf(plain)), "detekt-tr" to ended(Outcome.OK, listOf(typed)))

        val found = now.unresolved(null, alone = true, unsynced = true, resolves = resolving)

        assertThat(found).containsExactly("detekt", listOf(plain))
    }

    @Test
    fun `unfinished or failed analyses leave no unresolved findings`() {
        val now = snapshot("detekt" to CompletableFuture(), "detekt-tr" to ended(Outcome.FAILED, listOf(typed)))

        val found = now.unresolved(null, alone = true, unsynced = false, resolves = resolving)

        assertThat(found).containsExactly("detekt", emptyList<Finding>(), "detekt-tr", emptyList<Finding>())
    }

    @Test
    fun `includes compiler errors with findings from an analyzer that cannot detect compilation failures`() {
        val errors =
            snapshot(
                "lint" to ended(Outcome.OK, listOf(hardcoded)),
                "detekt-tr" to uncompiled("1 compiler errors", listOf(unresolvable))
            )
        val absent =
            snapshot(
                "lint" to ended(Outcome.OK, listOf(hardcoded)),
                "detekt-tr" to uncompiled("not built here", unbuilt = listOf(fixtures))
            )

        val read =
            listOf(errors, absent).map {
                it.introduced("lint", snapshot("lint" to ended(Outcome.OK)), AT_ONCE, alone = true) as Reading.Findings
            }

        assertThat(read.map { it.list }).containsExactly(listOf(hardcoded), listOf(hardcoded))
        assertThat(read.map { it.doubt }).containsExactly("1 compiler errors", "not built here").inOrder()
        assertThat(errors.unresolved(null, alone = true, unsynced = false, resolves = resolving)).containsEntry("lint", listOf(hardcoded))
    }

    @Test
    fun `reports just the analyzer's findings once the input compiles`() {
        val now = snapshot("lint" to ended(Outcome.OK, listOf(hardcoded)), "detekt-tr" to ended(Outcome.OK))

        val read = now.reading("lint", AT_ONCE) as Reading.Findings

        assertThat(read.list).containsExactly(hardcoded)
        assertThat(read.doubt).isNull()
    }

    @Test
    fun `withholds lint findings if compilation fails, is unsettled or uses stale classes`() {
        val stale = fixtures.copy(behind = "lib/src/F.kt, which declares F")
        val unbelieved =
            listOf(
                uncompiled("not analyzed yet", unbuilt = listOf(stale)),
                uncompiled("1 compiler errors", listOf(unresolvable), unsettled = true),
                uncompiled("the build generates more"),
                ended(Outcome.FAILED, note = "a build was rewriting the classes"),
                ended(Outcome.SKIPPED, note = "the module has no classes yet"),
            )

        val read = unbelieved.map { snapshot("lint" to ended(Outcome.OK, listOf(hardcoded)), "detekt-tr" to it).reading("lint", AT_ONCE) }

        assertThat(read.map { (it as? Reading.Unreliable)?.withheld }).containsExactly(1, 1, 1, 1, 1)
    }

    @Test
    fun `lists failed or degraded analyzers with the first reason the file was unanalyzed`() {
        val now =
            snapshot(
                "spotless" to ended(Outcome.OK),
                "detekt" to ended(Outcome.FAILED, note = "the tool could not run"),
                "detekt-tr" to ended(Outcome.DEGRADED, note = "not built here"),
            )

        val found = now.unanalyzed(resolving) { false }!!

        assertThat(found.analyzers).containsExactly("detekt", "detekt-tr").inOrder()
        assertThat(found.said).isEqualTo("the tool could not run")
        assertThat(found.unsettled).isFalse()
        assertThat(found.why).isEqualTo(Why.FAILED)
    }

    @Test
    fun `marks a file unanalyzed when a covering analyzer skips it and lists the reason and build tasks`() {
        val now =
            snapshot(
                "spotless" to ended(Outcome.OK),
                "lint" to ended(Outcome.SKIPPED, note = "no worktree has built a lint model", tasks = listOf(":app:lintModel")),
                "detekt-tr" to ended(Outcome.SKIPPED, note = "the module has no classes yet", tasks = listOf(":app:compileKotlin")),
            )

        val found = now.unanalyzed(resolving) { false }!!

        assertThat(found.analyzers).containsExactly("lint", "detekt-tr").inOrder()
        assertThat(found.said).isEqualTo("no worktree has built a lint model")
        assertThat(found.why).isEqualTo(Why.SKIPPED)
        assertThat(found.builders).containsExactly(":app:lintModel", ":app:compileKotlin").inOrder()
    }

    @Test
    fun `successful or pending analyses do not mark the file as unanalyzed`() {
        val now = snapshot("spotless" to ended(Outcome.OK), "detekt" to CompletableFuture())

        assertThat(now.unanalyzed(resolving) { false }).isNull()
    }

    @Test
    fun `checks sync only for type-aware analyzers and omits their failures while unsynced`() {
        var asked = 0
        val unsynced = {
            asked++
            true
        }
        val typedOnly = snapshot("detekt-tr" to ended(Outcome.DEGRADED, note = "1 compiler errors"))
        val plainOnly = snapshot("detekt" to ended(Outcome.FAILED))

        val left = typedOnly.unanalyzed(resolving, unsynced)
        val after = asked
        val kept = plainOnly.unanalyzed(resolving, unsynced)!!

        assertThat(left).isNull()
        assertThat(after).isEqualTo(1)
        assertThat(asked).isEqualTo(1)
        assertThat(kept.analyzers).containsExactly("detekt")
        assertThat(kept.said).isEmpty()
    }

    @Test
    fun `marks a file as unsettled when a build interrupts analysis`() {
        val now = snapshot("detekt" to ended(Outcome.FAILED, note = "a build was rewriting the classes", unsettled = true))

        assertThat(now.unanalyzed(resolving) { false }!!.unsettled).isTrue()
    }

    @Test
    fun `marks a file unmeasured when an analyzer finds issues but its baseline is unreliable`() {
        val before = snapshot("detekt" to ended(Outcome.DEGRADED, note = "did not compile"), "spotless" to ended(Outcome.OK))
        val now = snapshot("detekt" to ended(Outcome.OK, listOf(plain)), "spotless" to ended(Outcome.OK))

        val found = now.unmeasured(before, alone = true, resolves = resolving) { false }!!

        assertThat(found.analyzers).containsExactly("detekt")
        assertThat(found.said).isEqualTo("did not compile")
        assertThat(found.why).isEqualTo(Why.EARLIER)
        assertThat(found.unsettled).isFalse()
        assertThat(found.builders).isEmpty()
    }

    @Test
    fun `reports the earlier type resolution failure, the build that disrupted it and the rebuild tasks`() {
        val before =
            snapshot(
                "detekt-tr" to
                    ended(Outcome.FAILED, note = "a build was rewriting the classes", unsettled = true, tasks = listOf(":app:compileKotlin"))
            )
        val now = snapshot("detekt-tr" to ended(Outcome.OK, listOf(typed)))

        val found = now.unmeasured(before, alone = true, resolves = resolving) { false }!!

        assertThat(found.said).isEqualTo("a build was rewriting the classes")
        assertThat(found.unsettled).isTrue()
        assertThat(found.builders).containsExactly(":app:compileKotlin")
    }

    @Test
    fun `keeps a file measured if analyzers find nothing or their baselines are reliable`() {
        val unbelieved = snapshot("detekt" to ended(Outcome.DEGRADED))
        val believed = snapshot("detekt" to ended(Outcome.OK))
        val clean = snapshot("detekt" to ended(Outcome.OK))
        val holding = snapshot("detekt" to ended(Outcome.OK, listOf(plain)))

        assertThat(clean.unmeasured(unbelieved, alone = true, resolves = resolving) { false }).isNull()
        assertThat(holding.unmeasured(believed, alone = true, resolves = resolving) { false }).isNull()
        assertThat(holding.unmeasured(null, alone = true, resolves = resolving) { false }).isNull()
    }

    @Test
    fun `type resolution keeps the file measured while the build is unsynced`() {
        val before = snapshot("detekt-tr" to ended(Outcome.DEGRADED))
        val now = snapshot("detekt-tr" to ended(Outcome.OK, listOf(typed)))

        assertThat(now.unmeasured(before, alone = true, resolves = resolving) { true }).isNull()
        assertThat(now.unmeasured(before, alone = true, resolves = resolving) { false }!!.analyzers).containsExactly("detekt-tr")
    }

    @Test
    fun `without a baseline, analyzers with findings mark the file unmeasured and count none as introduced`() {
        val error = Finding("kotlin", "UNRESOLVED_REFERENCE", "Unresolved reference", 1, 1)
        val now =
            snapshot(
                "spotless" to ended(Outcome.OK),
                "detekt" to ended(Outcome.OK, listOf(plain)),
                "detekt-tr" to ended(Outcome.OK, listOf(typed))
            )
        val broken =
            snapshot(
                "spotless" to ended(Outcome.OK),
                "detekt-tr" to
                    CompletableFuture.completedFuture(
                        Analysis(Verdict(Outcome.DEGRADED, emptyList(), errors = listOf(error)), Duration.ZERO, false)
                    ),
            )

        val introduced = now.unresolved(null, alone = true, unsynced = false, resolves = resolving, known = false)
        val unplaced = now.unplaced(null, alone = false, unsynced = false, resolves = resolving, known = false)
        val unmeasured = now.unmeasured(null, alone = true, resolves = resolving, known = false) { false }!!

        assertThat(introduced.values.flatten()).isEmpty()
        assertThat(unplaced).isEmpty()
        assertThat(unmeasured.analyzers).containsExactly("detekt", "detekt-tr").inOrder()
        assertThat(unmeasured.why).isEqualTo(Why.UNTRACED)
        assertThat(unmeasured.said).isEmpty()
        assertThat(now.unmeasured(null, alone = true, resolves = resolving, known = true) { false }).isNull()
        assertThat(broken.introduced("detekt-tr", null, AT_ONCE, alone = true, known = false)).isInstanceOf(Reading.Unreliable::class.java)
        assertThat((broken.introduced("detekt-tr", null, AT_ONCE, alone = true) as Reading.Findings).list).containsExactly(error)
    }

    @Test
    fun `marks every finding in an unowned file as unplaced and none as introduced or unmeasured`() {
        val error = Finding("kotlin", "UNRESOLVED_REFERENCE", "Unresolved reference", 1, 1)
        val now =
            snapshot(
                "spotless" to ended(Outcome.OK),
                "detekt" to ended(Outcome.OK, listOf(plain)),
                "detekt-tr" to ended(Outcome.OK, listOf(typed))
            )
        val broken =
            snapshot(
                "spotless" to ended(Outcome.OK),
                "detekt-tr" to
                    CompletableFuture.completedFuture(
                        Analysis(Verdict(Outcome.DEGRADED, emptyList(), errors = listOf(error)), Duration.ZERO, false)
                    ),
            )

        val introduced = now.unresolved(null, alone = true, unsynced = false, resolves = resolving, shared = true)
        val unplaced = now.unplaced(null, alone = true, unsynced = false, resolves = resolving, shared = true)

        assertThat(introduced.values.flatten()).isEmpty()
        assertThat(unplaced).containsExactly("detekt", listOf(plain), "detekt-tr", listOf(typed))
        assertThat(now.unplaced(null, alone = true, unsynced = false, resolves = resolving)).isEmpty()
        assertThat(now.unmeasured(null, alone = true, resolves = resolving, shared = true) { false }).isNull()
        assertThat(broken.introduced("detekt-tr", null, AT_ONCE, alone = true, shared = true)).isInstanceOf(Reading.Unreliable::class.java)
    }

    @Test
    fun `checks every analyzer's baseline regardless of how many files the session changed`() {
        val lint = Finding("lint", "NewApi", "too new", 1, 1)
        val error = Finding("kotlin", "UNRESOLVED_REFERENCE", "Unresolved reference", 1, 1)
        val unread =
            snapshot(
                "spotless" to ended(Outcome.OK),
                "detekt" to ended(Outcome.OK),
                "detekt-tr" to CompletableFuture(),
                "lint" to CompletableFuture()
            )
        val now =
            snapshot(
                "spotless" to ended(Outcome.OK),
                "detekt" to ended(Outcome.OK, listOf(plain)),
                "detekt-tr" to ended(Outcome.OK, listOf(typed)),
                "lint" to ended(Outcome.OK, listOf(lint)),
            )
        val broken =
            snapshot(
                "spotless" to ended(Outcome.OK),
                "detekt-tr" to
                    CompletableFuture.completedFuture(
                        Analysis(Verdict(Outcome.DEGRADED, emptyList(), errors = listOf(error)), Duration.ZERO, false)
                    ),
            )
        val asked = { snapshot: Snapshot, analyzer: String, alone: Boolean ->
            snapshot.introduced(analyzer, unread, AT_ONCE, alone) is Reading.Pending
        }

        assertThat(listOf("detekt-tr", "lint").map { asked(now, it, true) }).containsExactly(true, true)
        assertThat(listOf("detekt-tr", "lint").map { asked(now, it, false) }).containsExactly(true, true)
        assertThat(
            listOf("detekt", "spotless").flatMap {
                listOf(asked(now, it, true), asked(now, it, false))
            }
        ).containsExactly(false, false, false, false)
        assertThat(listOf(true, false).map { asked(broken, "detekt-tr", it) }).containsExactly(true, true)
    }

    @Test
    fun `with multiple edits, leaves matching typed findings unattributed and marks the rest introduced`() {
        val added = Finding("detekt-tr", "Ignored", "ignores what the call returns", 2, 1)
        val before = snapshot("detekt" to ended(Outcome.OK, listOf(plain)), "detekt-tr" to ended(Outcome.OK, listOf(typed)))
        val now = snapshot("detekt" to ended(Outcome.OK, listOf(plain)), "detekt-tr" to ended(Outcome.OK, listOf(typed, added)))

        val introduced = now.unresolved(before, alone = false, unsynced = false, resolves = resolving)
        val unplaced = now.unplaced(before, alone = false, unsynced = false, resolves = resolving)
        val alone = now.unplaced(before, alone = true, unsynced = false, resolves = resolving)

        assertThat(introduced).containsExactly("detekt", emptyList<Finding>(), "detekt-tr", listOf(added))
        assertThat(unplaced).containsExactly("detekt-tr", listOf(typed))
        assertThat(alone).isEmpty()
    }

    @Test
    fun `with multiple files changed, leaves all typed findings unattributed if the baseline is unreliable`() {
        val before = snapshot("detekt" to ended(Outcome.DEGRADED), "detekt-tr" to ended(Outcome.DEGRADED))
        val now = snapshot("detekt" to ended(Outcome.OK, listOf(plain)), "detekt-tr" to ended(Outcome.OK, listOf(typed)))

        val introduced = now.unresolved(before, alone = false, unsynced = false, resolves = resolving)
        val unplaced = now.unplaced(before, alone = false, unsynced = false, resolves = resolving)
        val unmeasured = now.unmeasured(before, alone = false, resolves = resolving) { false }!!

        assertThat(introduced).containsExactly("detekt", emptyList<Finding>(), "detekt-tr", emptyList<Finding>())
        assertThat(unplaced).containsExactly("detekt-tr", listOf(typed))
        assertThat(unmeasured.analyzers).containsExactly("detekt")
    }

    @Test
    fun `new files always count all findings as introduced but typed findings stay unattributed until sync`() {
        val now = snapshot("detekt-tr" to ended(Outcome.OK, listOf(typed)))
        val before = snapshot("detekt-tr" to ended(Outcome.OK, listOf(typed)))

        assertThat(now.unresolved(null, alone = false, unsynced = false, resolves = resolving)).containsExactly("detekt-tr", listOf(typed))
        assertThat(now.unplaced(null, alone = false, unsynced = false, resolves = resolving)).isEmpty()
        assertThat(now.unplaced(before, alone = false, unsynced = true, resolves = resolving)).isEmpty()
    }
}
