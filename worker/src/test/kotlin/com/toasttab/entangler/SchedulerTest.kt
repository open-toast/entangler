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
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.engine.Holders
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories

private const val WARM_UP_RUNS = 3

private val RUN = Duration.ofMillis(2)
private val LIMIT = Duration.ofMillis(50)

private const val HOLDERS = 8
private const val UNANSWERED_SECONDS = 20L
private val RUN_SERIES = listOf("wait for a thread", "analysis")

private class Counting : Analyzer {
    val runs = AtomicInteger()
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)

    @Volatile
    var during: () -> Unit = {}
    override val id = "counting"

    override fun plan(target: Target): Plan =
        Plan.Run("fingerprint", null) {
            runs.incrementAndGet()
            during()
            if ("wait" in target.content) {
                entered.countDown()
                release.await()
            }
            check("boom" !in target.content) { "boom" }
            Verdict(Outcome.OK, emptyList())
        }
}

private class Breaking(
    override val id: String
) : Analyzer {
    val trims = ConcurrentLinkedQueue<Duration>()

    override fun plan(target: Target): Plan {
        check("plan" !in id) { "no plan for ${target.relPath}" }
        return Plan.Run("fingerprint", Plan.Session("$id:kept", "kept", listOf("kept"))) { Verdict(Outcome.OK, emptyList()) }
    }

    override fun reads(target: Target, changed: String): Boolean {
        check("reads" !in id) { "cannot say of $changed" }
        return changed.endsWith(".yml")
    }

    override fun trim(idle: Duration) {
        check("trim" !in id) { "cannot trim" }
        trims += idle
    }

    override fun release(environments: Collection<String>): Int {
        check("release" !in id) { "cannot release" }
        return environments.size
    }
}

class SchedulerTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("scheduler").createDirectories()
    private val worktree = Worktree(SPANS, directory, Repo(directory, Unwatched))
    private val stats = Stats(Journal(directory, "stats"), InstantSource.system()) { _, _ -> }
    private val clock = AtomicReference(Duration.ZERO)
    private val counting = Counting().also { it.during = ::pass }
    private val noted = ConcurrentLinkedQueue<String>()
    private val deadlines = FakeDeadlines()
    private val stalled = ConcurrentLinkedQueue<String>()
    private val ended = AtomicInteger()

    @Volatile
    private var atEnd: () -> Unit = {}

    private fun pass() {
        clock.updateAndGet { it + RUN }
    }

    private val keeping = Keeping()

    private fun scheduler(warmUpRuns: Int, stats: Stats = this.stats, onError: (String, Throwable) -> Unit): Scheduler =
        Scheduler(
            listOf(counting),
            ResultCache(10),
            warmUpRuns,
            stats,
            SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            Holders(HOLDERS),
            clock::get,
            deadlines,
            LIMIT,
            { stalled += it },
            {
                ended.incrementAndGet()
                atEnd()
            },
            onError,
        )

    private fun keeping(limit: Int): Scheduler =
        Scheduler(
            listOf(keeping),
            ResultCache(10),
            0,
            stats,
            SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            Holders(limit),
            clock::get,
            Never,
            LIMIT,
            {},
            {},
        ) { _, failure -> throw failure }

    private fun unrecorded(): Stats =
        object : Stats(Journal(directory, "unrecorded"), InstantSource.system(), { _, _ -> }) {
            override fun record(name: String, value: Long) {
                check(RUN_SERIES.none(name::startsWith)) { "cannot record $name" }
            }
        }

    private fun ask(scheduler: Scheduler, holder: String?, module: String, name: String) {
        scheduler.submit(target("class $name", "$module/$name.kt"), holder = holder).getValue("keeping").join()
    }

    private fun target(content: String, relPath: String = "src/A.kt"): Target =
        Target(worktree, relPath, content)

    @Test
    fun `analyzes content once and reuses the cached result`() {
        val scheduler = scheduler(0) { _, _ -> }

        val first = scheduler.submit(target("class A")).getValue("counting").join()
        val second = scheduler.submit(target("class A")).getValue("counting").join()

        assertThat(counting.runs.get()).isEqualTo(1)
        assertThat(first.cached).isFalse()
        assertThat(second.cached).isTrue()
    }

    @Test
    @Timeout(120)
    fun `returns and caches the result even if recording run timing fails`() {
        val scheduler = scheduler(0, unrecorded()) { _, _ -> }

        val first = scheduler.submit(target("class A")).getValue("counting").get(UNANSWERED_SECONDS, TimeUnit.SECONDS)
        val second = scheduler.submit(target("class A")).getValue("counting").get(UNANSWERED_SECONDS, TimeUnit.SECONDS)

        assertThat(listOf(first.verdict.outcome, second.verdict.outcome)).containsExactly(Outcome.OK, Outcome.OK)
        assertThat(counting.runs.get()).isEqualTo(1)
    }

    @Test
    @Timeout(120)
    fun `a successful run stays cached even if recording its duration fails`() {
        val scheduler = scheduler(0, unrecorded()) { _, _ -> }

        val first = scheduler.submit(target("class A")).getValue("counting").get(UNANSWERED_SECONDS, TimeUnit.SECONDS)
        val second = scheduler.submit(target("class A")).getValue("counting").get(UNANSWERED_SECONDS, TimeUnit.SECONDS)

        assertThat(listOf(first.cached, second.cached)).containsExactly(false, true).inOrder()
    }

    @Test
    @Timeout(120)
    fun `a failed run is retried even if recording its duration fails`() {
        val scheduler = scheduler(0, unrecorded()) { _, _ -> }

        val first = scheduler.submit(target("boom")).getValue("counting").get(UNANSWERED_SECONDS, TimeUnit.SECONDS)
        val second = scheduler.submit(target("boom")).getValue("counting").get(UNANSWERED_SECONDS, TimeUnit.SECONDS)

        assertThat(listOf(first.verdict.outcome, second.verdict.outcome)).containsExactly(Outcome.FAILED, Outcome.FAILED)
        assertThat(counting.runs.get()).isEqualTo(2)
    }

    @Test
    @Timeout(120)
    fun `warmup repeats the first run even if recording its duration fails`() {
        val scheduler = scheduler(WARM_UP_RUNS, unrecorded()) { _, _ -> }

        scheduler.submit(target("class A")).getValue("counting").get(UNANSWERED_SECONDS, TimeUnit.SECONDS)
        scheduler.settle()

        assertThat(counting.runs.get()).isEqualTo(1 + WARM_UP_RUNS)
    }

    private fun over(analyzers: List<Analyzer>): Scheduler =
        Scheduler(
            analyzers,
            ResultCache(10),
            0,
            stats,
            SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            Holders(HOLDERS),
            clock::get,
            Never,
            LIMIT,
            {},
            {},
        ) { what, failure -> noted += "$what: ${failure.message}" }

    @Test
    fun `replans only analyzers that read the changed file or fail the read check and reports failures`() {
        val scheduler = over(listOf(Breaking("breaks at reads"), Breaking("whole"), counting))

        val source = scheduler.reading(target("class A"), listOf("src/B.kt"))
        val config = scheduler.reading(target("class A"), listOf("src/B.kt", "config/detekt.yml"))

        assertThat(source).containsExactly("breaks at reads", "counting").inOrder()
        assertThat(config).containsExactly("breaks at reads", "whole", "counting").inOrder()
        assertThat(noted).containsExactly("breaks at reads reads: cannot say of src/B.kt", "breaks at reads reads: cannot say of src/B.kt")
    }

    @Test
    fun `reports planning failures, skips the failed analyzer and runs the others`() {
        val scheduler = over(listOf(Breaking("breaks at plan"), Breaking("whole")))

        val analyses = scheduler.submit(target("class A")).mapValues { it.value.join().verdict }

        assertThat(analyses.getValue("breaks at plan").outcome).isEqualTo(Outcome.SKIPPED)
        assertThat(analyses.getValue("breaks at plan").note).isEqualTo("plan failed: no plan for src/A.kt")
        assertThat(analyses.getValue("whole").outcome).isEqualTo(Outcome.OK)
        assertThat(noted).containsExactly("breaks at plan plan: no plan for src/A.kt")
    }

    @Test
    fun `asks every analyzer to trim idle resources and reports failures`() {
        val whole = Breaking("whole")
        val scheduler = over(listOf(Breaking("breaks at trim"), whole))

        scheduler.trim(Duration.ofMinutes(30))

        assertThat(whole.trims).containsExactly(Duration.ofMinutes(30))
        assertThat(noted).containsExactly("breaks at trim trim: cannot trim")
    }

    @Test
    fun `reports failures releasing an agent's compiler sessions and counts only sessions the others closed`() {
        val scheduler = over(listOf(Breaking("breaks at release"), Breaking("whole")))
        scheduler.submit(target("class A"), holder = "one").values.forEach { it.join() }

        val closed = scheduler.released("one")

        assertThat(closed).isEqualTo(1)
        assertThat(noted).containsExactly("breaks at release release: cannot release")
    }

    @Test
    fun `by default an analyzer formats nothing and has nothing to count, trim or release`() {
        val plain =
            object : Analyzer {
                override val id = "plain"

                override fun plan(target: Target): Plan =
                    Plan.Run("fingerprint", Plan.Session("plain:kept", "kept", listOf("kept"))) { Verdict(Outcome.OK, emptyList()) }
            }
        val scheduler = over(listOf(plain))
        scheduler.submit(target("class A"), holder = "one").getValue("plain").join()

        scheduler.trim(Duration.ofMinutes(30))
        val closed = scheduler.released("one")

        assertThat(plain.format(target("class A"))).isEqualTo(Formatting.NotCovered)
        assertThat(closed).isEqualTo(0)
        assertThat(scheduler.kept()).isEmpty()
        assertThat(noted).isEmpty()
    }

    @Test
    fun `releasing an agent session closes its compiler sessions unless another session holds them`() {
        val scheduler = keeping(HOLDERS)
        ask(scheduler, "one", "app", "A")
        ask(scheduler, "one", "lib", "B")
        ask(scheduler, "two", "app", "C")

        val first = scheduler.released("one")
        val again = scheduler.released("one")
        val second = scheduler.released("two")

        assertThat(listOf(first, again, second)).containsExactly(1, 0, 1).inOrder()
        assertThat(keeping.closed).containsExactly("lib", "app").inOrder()
        assertThat(scheduler.holding()).isEqualTo(0 to 0)
    }

    @Test
    fun `counts compiler session misses by reason only when a run builds a session`() {
        val scheduler = keeping(HOLDERS)
        ask(scheduler, "one", "app", "A")
        ask(scheduler, "one", "app", "B")
        scheduler.released("one")
        ask(scheduler, "one", "app", "C")
        stats.flush()

        val built = stats.report(Duration.ofHours(1)).lines().filter { it.startsWith("| sessions built, ") }

        assertThat(built.map { it.substringBefore(" |  |") })
            .containsExactly("| sessions built, keeping, evicted | 1", "| sessions built, keeping, first use | 1")
            .inOrder()
    }

    @Test
    fun `over the limit, the session with the oldest last request releases its compiler sessions`() {
        val scheduler = keeping(2)
        ask(scheduler, "one", "app", "A")
        ask(scheduler, "two", "lib", "B")
        ask(scheduler, "one", "app", "C")

        ask(scheduler, "three", "core", "D")

        assertThat(keeping.closed).containsExactly("lib")
        assertThat(scheduler.holding()).isEqualTo(2 to 1)
        assertThat(keeping.kept()).isEqualTo("2 sessions")
    }

    @Test
    fun `analysis without an agent session retains no compiler session`() {
        val scheduler = keeping(1)

        ask(scheduler, null, "app", "A")
        ask(scheduler, "one", "lib", "B")

        assertThat(scheduler.holding()).isEqualTo(1 to 0)
        assertThat(keeping.closed).isEmpty()
    }

    @Test
    fun `records a timed failure when analysis throws and skips caching it`() {
        val scheduler = scheduler(0) { where, failure -> noted += "$where: ${failure.message}" }

        val failed = scheduler.submit(target("boom")).getValue("counting").join()
        scheduler.submit(target("boom")).getValue("counting").join()

        assertThat(failed.verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(failed.verdict.note).contains("boom")
        assertThat(failed.took).isEqualTo(RUN)
        assertThat(noted).contains("counting on src/A.kt: boom")
        assertThat(counting.runs.get()).isEqualTo(2)
    }

    @Test
    fun `finishes the run even if recording the failure fails`() {
        val scheduler = scheduler(0) { _, _ -> error("the log is gone") }

        val failed = scheduler.submit(target("boom")).getValue("counting").join()
        scheduler.settle()

        assertThat(failed.verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(scheduler.underWay()).isEqualTo(0)
    }

    @Test
    fun `reports a still-running task when it reaches the time limit`() {
        val scheduler = scheduler(0) { _, _ -> }
        val hung = scheduler.submit(target("wait")).getValue("counting")
        counting.entered.await()

        deadlines.pass(LIMIT - RUN)
        val early = stalled.toList()
        deadlines.pass(RUN)

        assertThat(early).isEmpty()
        assertThat(stalled).containsExactly("counting on src/A.kt")
        counting.release.countDown()
        hung.join()
        scheduler.settle()
    }

    @Test
    fun `reports completion while still running with no timeout pending`() {
        val scheduler = scheduler(0) { _, _ -> }
        val seen = ConcurrentLinkedQueue<List<Int>>()
        atEnd = { seen += listOf(scheduler.underWay(), deadlines.size) }
        val run = scheduler.submit(target("wait")).getValue("counting")

        counting.release.countDown()
        run.join()
        scheduler.settle()

        assertThat(seen).containsExactly(listOf(1, 0))
    }

    @Test
    fun `finishing a run cancels its timeout and signals completion`() {
        val scheduler = scheduler(0) { _, _ -> }
        val run = scheduler.submit(target("wait")).getValue("counting")
        counting.entered.await()
        val during = deadlines.size

        counting.release.countDown()
        run.join()
        scheduler.settle()
        deadlines.pass(LIMIT)

        assertThat(during).isEqualTo(1)
        assertThat(deadlines.size).isEqualTo(0)
        assertThat(stalled).isEmpty()
        assertThat(ended.get()).isEqualTo(1)
    }

    @Test
    fun `times each warm-up run separately`() {
        val scheduler = scheduler(WARM_UP_RUNS) { _, _ -> }
        counting.during = { deadlines.pass(LIMIT.dividedBy(2)) }

        scheduler.submit(target("class A")).getValue("counting").join()
        scheduler.settle()

        assertThat(counting.runs.get()).isEqualTo(1 + WARM_UP_RUNS)
        assertThat(stalled).isEmpty()
    }

    @Test
    fun `skips warm-up after a failure and repeats the first successful run`() {
        val scheduler = scheduler(WARM_UP_RUNS) { _, _ -> }

        scheduler.submit(target("boom")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(1)

        scheduler.submit(target("class A")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(2 + WARM_UP_RUNS)
    }

    @Test
    fun `repeats only the analyzer's first run on a Kotlin file`() {
        val scheduler = scheduler(WARM_UP_RUNS) { _, _ -> }

        scheduler.submit(target("[versions]", "gradle/libs.versions.toml")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(1)

        scheduler.submit(target("class A")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(2 + WARM_UP_RUNS)

        scheduler.submit(target("class B", "src/B.kt")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(3 + WARM_UP_RUNS)
    }
}
