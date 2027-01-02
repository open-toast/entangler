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

package com.toasttab.entangler.guidance

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.engine.REPLANS
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.session.RETRIES
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createDirectories
import kotlin.io.path.readLines
import kotlin.io.path.writeText

internal class GuidanceRebuildTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    private fun plannedAgain(): Boolean {
        val before = marked.plans.size
        ticks.pass()
        settle()
        return marked.plans.size > before
    }

    private fun watching(watch: Path) {
        marked.watch = watch
        unsettle(CLEAN)
        ticks.pass()
        settle()
    }

    private fun logged(): List<String> =
        events.file
            .readLines()
            .flatMap { line -> parseObject(line)!!.list("analyses").map { it.toString() } }
            .filter { "\"analyzer\":\"detekt\"" in it && SOURCE in it }

    private fun quiet() {
        repeat(2) {
            ticks.pass()
            settle()
        }
    }

    @Test
    fun `the next prompt names files whose dependencies were rebuilding at the second Stop`() {
        sync()
        hook("SessionStart")
        unsettle(CLEAN)

        val ended = hook("Stop", ENDING_AGAIN)
        val entry = events.file.readLines().last()
        val prompted = said(hook("UserPromptSubmit"))

        assertThat(ended).isEqualTo(NOTHING)
        assertThat(entry).contains(""""held":true,"carried":["unfinished"],"""")
        assertThat(prompted).startsWith("entangler: a build was rewriting the classes $SOURCE compiles against while the analyzers ran")
        assertThat(events.file.readLines().last()).contains(""""notices":["rebuilding"],"""")
    }

    @Test
    fun `replans once classes stop changing and stays silent if the file is clean`() {
        unsettle(CLEAN)

        marked.rebuilding = false
        quiet()
        val prompted = hook("UserPromptSubmit")
        val stopped = hook("Stop")

        assertThat(prompted).doesNotContain("rewriting")
        assertThat(prompted).doesNotContain("is not finished")
        assertThat(stopped).isEqualTo(NOTHING)
        assertThat(logged().last()).contains("\"outcome\":\"OK\"")
        assertThat(logged().last()).contains("\"retries\":1")
        assertThat(ticks.waiting).isEqualTo(0)
    }

    @Test
    fun `reports findings in the next reply after retrying a file whose classes were being rebuilt`() {
        unsettle(AFTER)
        val during = hook("UserPromptSubmit")

        marked.rebuilding = false
        quiet()
        val after = said(hook("UserPromptSubmit"))

        assertThat(during).doesNotContain("Marked")
        assertThat(during).doesNotContain("rewriting")
        assertThat(after).contains("3:1 detekt Marked: asserts a value is not null")
    }

    @Test
    fun `retries the same content three times before reporting a rebuild at turn end`() {
        unsettle(AFTER)

        repeat(RETRIES) { quiet() }
        val waiting = ticks.waiting
        val during = hook("UserPromptSubmit")
        val stopped = holding(hook("Stop"))
        val last = hook("Stop")

        assertThat(waiting).isEqualTo(1)
        assertThat(during).doesNotContain("rewriting")
        assertThat(stopped).startsWith("entangler: a build was rewriting the classes ")
        assertThat(stopped).contains("run ${home.launcher} check ")
        assertThat(stopped).doesNotContain("could not be completed")
        assertThat(last).isEqualTo(NOTHING)
        assertThat(marked.plans.count { it.first.endsWith(SOURCE) }).isAtLeast(RETRIES + 1)
    }

    @Test
    fun `immediately replans when another input changes and reports only the retry result`() {
        sync()
        hook("SessionStart")
        marked.outrun.set(1)
        synced.main.resolve(SOURCE).writeText(AFTER)

        val edited = hook("PostToolUse", EDIT)
        settle()
        val stopped = hook("Stop")

        assertThat(edited + stopped).contains("3:1 detekt Marked: asserts a value is not null")
        assertThat(edited + stopped).doesNotContain("is not finished")
        assertThat(edited + stopped).doesNotContain("could not be completed")
        assertThat(edited + stopped).doesNotContain("written")
        assertThat(logged().single()).contains("\"outcome\":\"OK\"")
        assertThat(marked.outran.get()).isEqualTo(1)
        assertThat(ticks.waiting).isEqualTo(0)
    }

    @Test
    fun `retries repeated outruns like an unsettled build and reports what changed once`() {
        sync()
        marked.outrun.set(-1)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        val first = holding(hook("Stop"))
        settle()
        repeat(RETRIES) { quiet() }
        val during = said(hook("UserPromptSubmit"))
        val entry = events.file.readLines().last()
        val last = hook("Stop")

        assertThat(first).startsWith("entangler: static analysis of $SOURCE is not finished")
        assertThat(entry).contains(""""notices":["standing","outrun"],"""")
        assertThat(
            during
        ).contains("entangler: source files that $SOURCE is analyzed beside were written each time the analyzers were about to run")
        assertThat(during).contains("run ${home.launcher} check ")
        assertThat(during).doesNotContain("a build was rewriting")
        assertThat(during).doesNotContain("could not be completed")
        assertThat(last).isEqualTo(NOTHING)
        assertThat(marked.outran.get()).isAtLeast((1 + RETRIES) * (1 + REPLANS))
    }

    @Test
    fun `replans after git gives no answer and reports the finding once git responds`() {
        marked.silent = true
        unsettle(AFTER)
        val during = hook("UserPromptSubmit")

        marked.rebuilding = false
        quiet()
        val after = said(hook("UserPromptSubmit"))

        assertThat(during).doesNotContain("Marked")
        assertThat(during).doesNotContain("git gave no answer")
        assertThat(after).contains("3:1 detekt Marked: asserts a value is not null")
    }

    @Test
    fun `reports repeated missing git responses without blaming a build`() {
        marked.silent = true
        unsettle(AFTER)

        repeat(RETRIES) { quiet() }
        val stopped = holding(hook("Stop"))
        val entry = events.file.readLines().last()
        val last = hook("Stop")

        assertThat(stopped).startsWith("entangler: git gave no answer each time the analyzers asked it what to check $SOURCE against")
        assertThat(entry).contains(""""hold":["silent"],"""")
        assertThat(stopped).contains("Run ${home.launcher} check ")
        assertThat(stopped).doesNotContain("a build was rewriting")
        assertThat(stopped).doesNotContain("could not be completed")
        assertThat(last).isEqualTo(NOTHING)
    }

    @Test
    fun `after retries stop, reports a previously unfinished file once in the next reply without blocking`() {
        unsettle(AFTER)

        val early = holding(hook("Stop"))
        settle()
        repeat(RETRIES) { quiet() }
        val later = hook("Stop")
        settle()
        val told = hook("UserPromptSubmit")
        val entries = events.file.readLines().takeLast(2).joinToString("\n")
        val again = hook("UserPromptSubmit")

        assertThat(early).startsWith("entangler: static analysis of $SOURCE is not finished")
        assertWithMessage(entries).that(later).isEqualTo(NOTHING)
        assertWithMessage(entries).that(told).contains("entangler: a build was rewriting the classes ")
        assertThat(told).contains(SOURCE)
        assertThat(again).doesNotContain("rewriting")
    }

    @Test
    @Timeout(60)
    fun `reports exhausted retries once, only after the runs started at a later turn end finish`() {
        unsettle(AFTER)
        hook("Stop")
        settle()
        repeat(RETRIES) { quiet() }
        val gate = CountDownLatch(1)
        marked.gate = gate

        val later = hook("Stop")
        marked.waiting.acquire()
        val during = hook("UserPromptSubmit")
        marked.gate = null
        gate.countDown()
        settle()
        val told = hook("UserPromptSubmit")
        val entries = events.file.readLines().takeLast(3).joinToString("\n")
        val again = hook("UserPromptSubmit")

        assertWithMessage(entries).that(later).isEqualTo(NOTHING)
        assertWithMessage(entries).that(during).doesNotContain("rewriting")
        assertWithMessage(entries).that(told).contains("entangler: a build was rewriting the classes ")
        assertThat(again).doesNotContain("rewriting")
    }

    @Test
    fun `replans only after the changed class directory stays stable for one polling interval`() {
        val classes = synced.base.resolve("out/classes")
        val marker = classes.resolve("META-INF").createDirectories().resolve("app.kotlin_module")
        marker.writeText("module")
        watching(classes)

        classes.resolve("A.class").writeText("first")
        val added = plannedAgain()
        Files.setLastModifiedTime(marker, FileTime.from(Instant.parse("2030-01-01T00:00:00Z")))
        val compiled = plannedAgain()
        classes.resolve("A.class").writeText("second, and longer")
        val rewritten = plannedAgain()
        val still = plannedAgain()

        assertThat(listOf(added, compiled, rewritten)).containsExactly(false, false, false)
        assertThat(still).isTrue()
    }

    @Test
    fun `replans once the missing class directory returns and stabilizes`() {
        val classes = synced.base.resolve("out/classes")
        watching(classes)

        val gone = plannedAgain()
        classes.createDirectories().resolve("A.class").writeText("first")
        val back = plannedAgain()
        val still = plannedAgain()

        assertThat(listOf(gone, back)).containsExactly(false, false)
        assertThat(still).isTrue()
    }

    @Test
    fun `replans once the missing jar returns and stays unchanged for one polling interval`() {
        val jar = synced.base.resolve("out/classes.jar")
        watching(jar)

        val gone = plannedAgain()
        jar.parent.createDirectories()
        jar.writeText("first")
        val back = plannedAgain()
        jar.writeText("second, and longer")
        val written = plannedAgain()
        val still = plannedAgain()

        assertThat(listOf(gone, back, written)).containsExactly(false, false, false)
        assertThat(still).isTrue()
    }

    @Test
    fun `stops retrying if classes are still changing five minutes after the first unsettled run`() {
        time = Instant.parse("2030-01-01T00:00:00Z")
        unsettle(AFTER)
        ticks.pass()
        settle()

        time = Instant.parse("2030-01-01T00:05:00Z")
        val before = marked.plans.size
        ticks.pass()
        settle()
        val waiting = ticks.waiting
        val planned = marked.plans.size
        val stopped = holding(hook("Stop"))

        assertThat(waiting).isEqualTo(0)
        assertThat(planned).isEqualTo(before)
        assertThat(stopped).startsWith("entangler: a build was rewriting the classes ")
    }

    @Test
    fun `cancels the pending retry and analyzes the new content when the file changes`() {
        unsettle(CLEAN)
        ticks.pass()
        settle()

        marked.rebuilding = false
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)
        settle()
        val planned = marked.plans.size
        ticks.pass()
        settle()

        assertThat(marked.plans.size).isEqualTo(planned)
        assertThat(ticks.waiting).isEqualTo(0)
        assertThat(edited + hook("UserPromptSubmit")).contains("detekt Marked")
        assertThat(logged().none { "retries" in it }).isTrue()
    }

    @Test
    fun `skips the rebuild retry if the file changed before the first scan after an unsettled run`() {
        unsettle(CLEAN)
        marked.rebuilding = false
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        val planned = marked.plans.size

        ticks.pass()
        settle()

        assertThat(marked.plans.size).isEqualTo(planned)
        assertThat(ticks.waiting).isEqualTo(0)
    }

    @Test
    fun `leaves the retry to sync if the build script changes while the file waits`() {
        unsettle(CLEAN)
        ticks.pass()
        settle()

        synced.main.resolve("app/build.gradle").writeText("// changed\n")
        val planned = marked.plans.size
        ticks.pass()
        settle()

        assertThat(marked.plans.size).isEqualTo(planned)
        assertThat(ticks.waiting).isEqualTo(0)
    }

    @Test
    fun `drops pending retries when the session goes idle`() {
        unsettle(CLEAN)
        ticks.pass()
        settle()

        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()
        val planned = marked.plans.size
        ticks.pass()
        settle()

        assertThat(marked.plans.size).isEqualTo(planned)
        assertThat(ticks.waiting).isEqualTo(0)
    }

    @Test
    fun `lists a file awaiting retry as unfinished at the first turn end only`() {
        unsettle(CLEAN)
        ticks.pass()
        settle()

        val first = holding(hook("Stop"))
        val second = hook("Stop")
        settle()
        marked.rebuilding = false
        quiet()
        val third = hook("Stop")

        assertThat(first)
            .isEqualTo(
                "entangler: static analysis of $SOURCE is not finished, so what it finds is not known yet. Before you finish, run " +
                    "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
            )
        assertThat(second).isEqualTo(NOTHING)
        assertThat(third).isEqualTo(NOTHING)
    }

    @Test
    fun `blocks the end of the turn again if the file changes and still cannot be analyzed`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop")
        synced.main.resolve(SOURCE).writeText("$UNCOMPILED\n")
        hook("PostToolUse", EDIT)
        settle()

        assertThat(holding(hook("Stop"))).contains("could not be completed")
    }
}
