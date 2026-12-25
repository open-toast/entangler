package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Analyzer
import com.toasttab.entangler.engine.Outcome
import com.toasttab.entangler.engine.Plan
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.engine.Verdict
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val WARM_UP_RUNS = 3

private class Counting : Analyzer {
    val runs = AtomicInteger()
    override val id = "counting"

    override fun plan(target: Target): Plan =
        Plan.Run("fingerprint", null, null) {
            runs.incrementAndGet()
            Thread.sleep(Duration.ofMillis(2))
            check("boom" !in target.content) { "boom" }
            Verdict(Outcome.OK, emptyList())
        }
}

class SchedulerTest {
    private val directory = Files.createTempDirectory("scheduler")
    private val worktree = Worktree(directory, Repo(directory))
    private val stats = Stats(Journal(directory, "stats"), InstantSource.system()) { _, _ -> }
    private val counting = Counting()
    private val noted = ConcurrentLinkedQueue<String>()

    private fun scheduler(warmUpRuns: Int, onError: (String, Throwable) -> Unit): Scheduler =
        Scheduler(listOf(counting), ResultCache(10), warmUpRuns, stats, SessionHistory(Duration.ofMinutes(1), InstantSource.system()), onError)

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
    fun `records a timed failure when analysis throws and skips caching it`() {
        val scheduler = scheduler(0) { where, failure -> noted += "$where: ${failure.message}" }

        val failed = scheduler.submit(target("boom")).getValue("counting").join()
        scheduler.submit(target("boom")).getValue("counting").join()

        assertThat(failed.outcome).isEqualTo(Outcome.FAILED)
        assertThat(failed.note).contains("boom")
        assertThat(failed.took).isGreaterThan(Duration.ofMillis(1))
        assertThat(noted).contains("counting on src/A.kt: boom")
        assertThat(counting.runs.get()).isEqualTo(2)
    }

    @Test
    fun `finishes the run even if recording the failure fails`() {
        val scheduler = scheduler(0) { _, _ -> error("the log is gone") }

        val failed = scheduler.submit(target("boom")).getValue("counting").get(10, TimeUnit.SECONDS)

        assertThat(failed.outcome).isEqualTo(Outcome.FAILED)
        await { scheduler.underWay() == 0 }
    }

    @Test
    fun `repeats only the analyzer's first run on a Kotlin file`() {
        val scheduler = scheduler(WARM_UP_RUNS) { _, _ -> }

        scheduler.submit(target("[versions]", "gradle/libs.versions.toml")).getValue("counting").join()
        await { scheduler.underWay() == 0 }
        assertThat(counting.runs.get()).isEqualTo(1)

        scheduler.submit(target("class A")).getValue("counting").join()
        await { scheduler.underWay() == 0 }
        assertThat(counting.runs.get()).isEqualTo(2 + WARM_UP_RUNS)

        scheduler.submit(target("class B", "src/B.kt")).getValue("counting").join()
        await { scheduler.underWay() == 0 }
        assertThat(counting.runs.get()).isEqualTo(3 + WARM_UP_RUNS)
    }
}
