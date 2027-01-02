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
import com.toasttab.entangler.SPANS
import com.toasttab.entangler.USER_HOME
import com.toasttab.entangler.Unwatched
import com.toasttab.entangler.cli.Check
import com.toasttab.entangler.cli.Report
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.log.CheckTimings
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.InstantSource
import kotlin.io.path.writeText

internal class GuidanceAdviceTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    fun `check on a directory checks files the branch changed under it`() {
        sync()
        branchFromHere()
        synced.main.resolve(OTHER).writeText(MARKED)
        val check = Check(Worktrees(SPANS, Unwatched, USER_HOME), wirings, scheduler, InstantSource.system()) {}

        val printed = check.print(listOf(synced.main))

        assertThat(printed).contains("$OTHER\n")
        assertThat(printed).contains("2:1 Marked")
        assertThat(printed).doesNotContain(SOURCE)
        assertThat(check.print(listOf(synced.main.resolve("gradle")))).contains("the branch changes no file here that an analyzer covers")
    }

    @Test
    fun `check reports that the file does not exist`() {
        val missing = synced.main.resolve("Gone.kt")

        assertThat(
            Check(Worktrees(SPANS, Unwatched, USER_HOME), wirings, scheduler, InstantSource.system()) {
            }.print(listOf(missing))
        ).startsWith("$missing: no such file\n")
    }

    @Test
    fun `analyzes files on read before any edit and ignores files outside checkouts`() {
        sync()
        val read = synced.main.resolve(OTHER).also { it.writeText(MARKED) }
        val outside = synced.base.resolve("Outside.kt").also { it.writeText(MARKED) }
        marked.plans.clear()

        val inside = hook("PostToolUse", ""","tool_name":"Read","tool_input":{"file_path":"$read"}""")
        val beyond = hook("PostToolUse", ""","tool_name":"Read","tool_input":{"file_path":"$outside"}""")
        settle()

        assertThat(listOf(inside, beyond)).containsExactly(NOTHING, NOTHING)
        assertThat(marked.plans.map { it.first }.distinct()).containsExactly(read)
        assertThat(holding(hook("Stop"))).isNull()
    }

    @Test
    fun `uses read-only analysis for reads but not for edits or proposed edits`() {
        sync()
        val read = synced.main.resolve(OTHER).also { it.writeText(MARKED) }
        synced.main.resolve(SOURCE).writeText(AFTER)
        marked.plans.clear()

        hook("PostToolUse", ""","tool_name":"Read","tool_input":{"file_path":"$read"}""")
        hook("PreToolUse", PROPOSAL)
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", PROPOSAL)
        settle()

        assertThat(marked.plans.map { it.first }.distinct()).containsExactly(read, synced.main.resolve(SOURCE))
        assertThat(marked.onlyRead.distinct()).containsExactly(read)
    }

    @Test
    fun `timed checks report per-analyzer findings and cache hits for supplied content even if disk differs`() {
        sync()
        val check = Check(Worktrees(SPANS, Unwatched, USER_HOME), wirings, scheduler, InstantSource.system()) {}
        val file = synced.main.resolve(OTHER).toString()

        val first = CheckTimings.read(check.timings(file, MARKED))!!.analyses!!.single { it.analyzer == "detekt" }
        val again = CheckTimings.read(check.timings(file, MARKED))!!.analyses!!.single { it.analyzer == "detekt" }

        assertThat(first.outcome).isEqualTo("OK")
        assertThat(first.found.single()).startsWith("2:1 Marked ")
        assertThat(first.cached).isFalse()
        assertThat(first.totalMicros).isAtLeast(0)
        assertThat(again.cached).isTrue()
        assertThat(again.found).isEqualTo(first.found)
    }

    @Test
    fun `a timed check rejects a relative path instead of resolving it from the worker directory`() {
        sync()
        val relative = Path.of("").toAbsolutePath().relativize(synced.main.resolve(OTHER))

        val timings =
            CheckTimings.read(
                Check(Worktrees(SPANS, Unwatched, USER_HOME), wirings, scheduler, InstantSource.system()) {
                }.timings(relative.toString(), MARKED)
            )!!

        assertThat(timings.error).isEqualTo("$relative: not an absolute path, and the worker does not know the directory it was typed in")
        assertThat(timings.analyses).isNull()
    }

    @Test
    fun `timed checks report paths outside checkouts and skip analysis`() {
        val outside = synced.base.resolve("Outside.kt")

        val timings =
            CheckTimings.read(
                Check(Worktrees(SPANS, Unwatched, USER_HOME), wirings, scheduler, InstantSource.system()) {
                }.timings(outside.toString(), MARKED)
            )!!

        assertThat(timings.error).isEqualTo("$outside: not in a git checkout with a Gradle wrapper")
        assertThat(timings.analyses).isNull()
    }

    @Test
    fun `lists covered Gradle tasks once at session start in a synced checkout`() {
        sync()

        val started = said(hook("SessionStart"))

        assertThat(started).contains("the analyzers behind the Gradle tasks detekt check each source file you change")
        assertThat(started).doesNotContain("lint")
        assertThat(started).doesNotContain("Compiler errors")
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `tells the session that compiler errors are also reported when detekt tasks resolve types`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()

        val started = said(hook("SessionStart"))

        assertThat(started).contains(
            "by name. Compiler errors in the Kotlin files you change are reported the same way, so compile through Gradle only to " +
                "check other files that use what you changed. To verify in seconds"
        )
    }

    @Test
    fun `explains lint coverage limits at session start when the checkout runs lint`() {
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", LINTED), emptyMap())
        sync()

        assertThat(said(hook("SessionStart")))
            .contains("One exception: lint here reads Kotlin files, a module's own build scripts and its XML resources")
    }

    @Test
    fun `shows guidance at the first prompt after sync if the session started before sync`() {
        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(hook("SessionStart")).isEqualTo(NOTHING)
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        hook("PostToolUse", EDIT)
        letSync()
        val prompted = said(hook("UserPromptSubmit"))

        assertThat(prompted).contains("the analyzers behind the Gradle tasks detekt check each source file you change")
    }

    @Test
    fun `counts findings reported to the session and those still present`() {
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        letSync()
        hook("Stop")

        val report = Report.render(events.file).lines().map { it.trim().replace(Regex(" +"), " ") }

        assertThat(report).containsAtLeast(
            "events 2, sessions 1",
            "findings told to the agent: 1, withheld as unreliable: 0",
            "1 detekt Marked",
            "turn ends 1, blocked 1, findings fixed before the turn ended 0, still present 1",
        )
    }

    @Test
    fun `counts a finding as fixed if it is gone at the end of a later turn`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        hook("Stop")
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        hook("Stop")

        assertThat(Report.render(events.file)).contains("turn ends 2, blocked 1, findings fixed before the turn ended 1, still present 1")
    }

    @Test
    fun `format and check commands pass paths with spaces as a single argument`() {
        sync()
        synced.main.resolve(SPACED).writeText("class TwoWords \n")

        val edited = hook("PostToolUse", SPACED_EDIT)
        settle()
        val told = edited + hook("UserPromptSubmit")

        assertThat(told).contains("To format: ${home.launcher} format '${synced.main.resolve(SPACED)}'")
        assertThat(holding(hook("Stop"))).isEqualTo(
            naming(SPACED, "1:1 detekt format: ends in a space") +
                "A formatter changes more than the line shown. Run this command and do not format by hand.\n" +
                "To format: ${home.launcher} format '${synced.main.resolve(SPACED)}'\n"
        )
    }

    @Test
    fun `uses absolute paths for files outside the session's working directory`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        val stop = CLAUDE.event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s","cwd":"${synced.main.resolve("gradle")}"}""")!!)!!

        assertThat(guidance.handle(stop).hold).isEqualTo(naming(synced.main.resolve(SOURCE).toString(), asserted(3)))
    }
}
