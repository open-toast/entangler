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
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.REPLANS
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories

private class Beside : Analyzer {
    val held = AtomicInteger()
    val writes = AtomicInteger()
    val plans = AtomicInteger()
    val runs = AtomicInteger()
    val closed = ConcurrentLinkedQueue<String>()

    @Volatile
    var written: () -> Unit = {}

    @Volatile
    var covers = true

    @Volatile
    var unable: String? = null

    @Volatile
    var broken: Throwable? = null
    override val id = "beside"

    override fun plan(target: Target): Plan {
        if (plans.incrementAndGet() > 1) {
            broken?.let { throw it }
        }
        val read = held.get()
        return when {
            !covers -> Plan.NotApplicable

            unable != null -> Plan.Skip("unable", checkNotNull(unable))

            else ->
                Plan.Run("read $read", Plan.Session("beside:$read", "beside", listOf("session $read"))) {
                    runs.incrementAndGet()
                    if (writes.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                        held.incrementAndGet()
                        written()
                    }
                    if (held.get() == read) {
                        Verdict(Outcome.OK, listOf(Finding(id, "Read", "read $read", 1, 1)))
                    } else {
                        Verdict(Outcome.FAILED, emptyList(), "written while the file waited", unsettled = true, outrun = true)
                    }
                }
        }
    }

    override fun release(environments: Collection<String>): Int {
        closed += environments
        return environments.size
    }
}

class OutrunTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("outrun").createDirectories()
    private val worktree = Worktree(SPANS, directory, Repo(directory, Unwatched))
    private val stats = Stats(Journal(directory, "stats"), InstantSource.system()) { _, failure -> throw failure }
    private val beside = Beside()
    private val scheduler =
        Scheduler(
            listOf(beside),
            ResultCache(10),
            0,
            stats,
            SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            Holders(8),
            ::monotonic,
            Never,
            Duration.ofMinutes(5),
            {},
            {},
        ) { _, failure -> throw failure }

    private fun submitted(holder: String? = null) =
        scheduler.submit(Target(worktree, "src/A.kt", "class A"), holder = holder).getValue("beside")

    private fun ask(holder: String? = null) =
        submitted(holder).join()

    @Test
    @Timeout(120)
    fun `reports failure if replanning after an outrun throws and runs again on the next request`() {
        beside.writes.set(1)
        beside.broken = NoClassDefFoundError("a class of the analyzer is gone")

        val failed = runCatching { submitted().get(UNANSWERED_SECONDS, TimeUnit.SECONDS) }
        beside.broken = null
        val next = runCatching { submitted().get(UNANSWERED_SECONDS, TimeUnit.SECONDS) }

        assertThat(failed.getOrThrow().verdict.note).isEqualTo("java.lang.NoClassDefFoundError: a class of the analyzer is gone")
        assertThat(failed.getOrThrow().verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(next.getOrThrow().verdict.outcome).isEqualTo(Outcome.OK)
    }

    @Test
    fun `immediately replans and returns the retry result when a plan input changes during analysis`() {
        beside.writes.set(1)

        val analysis = ask()

        assertThat(analysis.verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(analysis.verdict.findings.map { it.message }).containsExactly("read 1")
        assertThat(analysis.verdict.outrun).isFalse()
        assertThat(listOf(beside.plans.get(), beside.runs.get())).containsExactly(2, 2).inOrder()
    }

    @Test
    fun `caches the retry result only for the new plan's inputs`() {
        beside.writes.set(1)
        ask()

        val again = ask()
        beside.held.set(0)
        val before = ask()

        assertThat(again.cached).isTrue()
        assertThat(again.verdict.findings.map { it.message }).containsExactly("read 1")
        assertThat(before.cached).isFalse()
        assertThat(before.verdict.findings.map { it.message }).containsExactly("read 0")
        assertThat(beside.runs.get()).isEqualTo(3)
    }

    @Test
    fun `retries three times when every plan is outrun and reports unsettled without caching the result`() {
        beside.writes.set(Int.MAX_VALUE)

        val analysis = ask()
        val planned = beside.plans.get()
        beside.writes.set(0)
        val later = ask()

        assertThat(analysis.verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(analysis.verdict.outrun).isTrue()
        assertThat(analysis.verdict.unsettled).isTrue()
        assertThat(planned).isEqualTo(1 + REPLANS)
        assertThat(later.cached).isFalse()
        assertThat(later.verdict.findings.map { it.message }).containsExactly("read ${1 + REPLANS}")
    }

    @Test
    fun `returns the full result when only the last retry succeeds`() {
        beside.writes.set(REPLANS)

        val analysis = ask()

        assertThat(analysis.verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(analysis.verdict.findings.map { it.message }).containsExactly("read $REPLANS")
    }

    @Test
    fun `returns an unrunnable retry plan without caching it`() {
        beside.writes.set(1)
        beside.written = { beside.unable = "nothing is built yet" }

        val analysis = ask()
        beside.unable = null
        val later = ask()

        assertThat(analysis.verdict.outcome).isEqualTo(Outcome.SKIPPED)
        assertThat(analysis.verdict.note).isEqualTo("nothing is built yet")
        assertThat(later.cached).isFalse()
        assertThat(later.verdict.outcome).isEqualTo(Outcome.OK)
    }

    @Test
    fun `returns outrun if the analyzer no longer covers the file on retry`() {
        beside.writes.set(1)
        beside.written = { beside.covers = false }

        val analysis = ask()

        assertThat(analysis.verdict.outrun).isTrue()
        assertThat(beside.plans.get()).isEqualTo(2)
    }

    @Test
    fun `the agent session holds the retry plan's compiler sessions`() {
        beside.writes.set(1)
        ask(holder = "one")

        val closed = scheduler.released("one")

        assertThat(closed).isEqualTo(2)
        assertThat(beside.closed).containsExactly("session 0", "session 1")
    }
}

private const val UNANSWERED_SECONDS = 20L
