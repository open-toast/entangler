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
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.cli.Report
import com.toasttab.entangler.corrupt
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.parseObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import kotlin.io.path.deleteExisting
import kotlin.io.path.readLines
import kotlin.io.path.writeText

internal class GuidanceBaselineTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    fun `idle sessions release compiler sessions and only get new findings when they resume`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)
        settle()
        val told = edited + hook("UserPromptSubmit")
        ahead += IDLE + Duration.ofMinutes(1)

        val rested = sessions.rest()
        val returned = hook("UserPromptSubmit")
        settle()
        val again = hook("UserPromptSubmit")
        synced.main.resolve(SOURCE).writeText(LONGER)
        val changed = hook("PostToolUse", EDIT)
        settle()
        val later = changed + hook("UserPromptSubmit")
        hook("Stop")

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(rested).isEqualTo(1)
        assertThat(marked.released).containsExactly("marked")
        assertThat(returned + again).doesNotContain("detekt Marked")
        assertThat(later).contains("4:1 detekt Marked")
        assertThat(later).doesNotContain("3:1 detekt Marked")
        assertThat(guidance.left("s").map { it.finding.line }).containsExactly(3, 4).inOrder()
    }

    @Test
    fun `blocks turn end again after idle if the file still cannot be analyzed`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        val first = holding(hook("Stop"))
        val second = hook("Stop")
        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()

        val returned = holding(hook("Stop"))

        assertThat(first).startsWith("entangler: static analysis could not be completed here for ")
        assertThat(second).isEqualTo(NOTHING)
        assertThat(returned).isEqualTo(first)
    }

    @Test
    @Timeout(60)
    fun `an event waiting without the session lock keeps the session active past the idle timeout`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.planning = gate
        val asked = CompletableFuture.supplyAsync { said(hook("PreToolUse", GRADLE)) }
        marked.held.acquire()

        ahead += IDLE + Duration.ofMinutes(1)
        val rested = sessions.rest()
        gate.countDown()

        assertThat(rested).isEqualTo(0)
        assertThat(asked.join()).contains("$SOURCE\n  3:1 detekt Marked")
        assertThat(sessions.resting).isEqualTo(0)
    }

    @Test
    fun `after idle, reports session changes but excludes preexisting uncommitted changes`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PreToolUse", EDIT)
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", EDIT)
        settle()
        val first = held()
        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()

        val returned = held()

        assertThat(lines(first)).containsExactly(4)
        assertThat(lines(returned)).containsExactly(4)
    }

    @Test
    fun `after idle, still checks the session's file when git can no longer read its committed content`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()
        corrupt(synced.main, BEFORE)

        hook("UserPromptSubmit")
        settle()
        val stopped = holding(hook("Stop"))

        assertThat(stopped).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `on resume skips files that have disappeared`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()
        synced.main.resolve(SOURCE).deleteExisting()

        val returned = hook("UserPromptSubmit")
        settle()
        val stopped = hook("Stop")

        assertThat(returned + stopped).doesNotContain("detekt Marked")
        assertThat(stopped).isEqualTo(NOTHING)
    }

    @Test
    fun `uses the same one-line message as the reason for blocking the turn`() {
        sync()
        hook("SessionStart", harness = CODEX)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL, CODEX)

        val stopped = parseObject(hook("Stop", harness = CODEX))!!

        assertThat(stopped.str("decision")).isEqualTo("block")
        assertThat(stopped.str("reason")).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `ignores proposed edits that were never applied`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)

        val proposed = hook("PreToolUse", PROPOSAL)
        settle()
        val told = edited + proposed + hook("UserPromptSubmit")

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(told).doesNotContain("4:1 detekt Marked")
    }

    @Test
    fun `omits existing findings even if the analyzer couldn't check the file at first`() {
        sync()
        marked.able = false
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        marked.able = true
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", EDIT)
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).contains("4:1 detekt Marked")
        assertThat(reason).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `reports compiler errors confirmed by type resolution if the file previously compiled`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(MISTYPED)
        hook("PostToolUse", EDIT)

        assertThat(held()).contains("3:1 kotlin NO_VALUE_FOR_PARAMETER: No value passed")
    }

    @Test
    fun `counts a resolved compiler error as fixed and reports it again if it returns`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(MISTYPED)
        hook("PostToolUse", EDIT)
        assertThat(held()).contains("3:1 kotlin NO_VALUE_FOR_PARAMETER")
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        assertThat(hook("Stop")).isEqualTo(NOTHING)

        synced.main.resolve(SOURCE).writeText(MISTYPED)

        assertThat(said(hook("PostToolUse", EDIT))).contains("3:1 kotlin NO_VALUE_FOR_PARAMETER")
        assertThat(Report.render(events.file)).contains("turn ends 2, blocked 1, findings fixed before the turn ended 1, still present 1")
    }

    @Test
    fun `reports compiler errors that would fail a Gradle task that resolves types`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()
        typed.on = true
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(MISTYPED)

        val advised = said(hook("PreToolUse", TYPED_GRADLE))

        assertThat(advised).contains("the analyzers behind detektMain report these problems")
        assertThat(advised).contains("$SOURCE\n  3:1 kotlin NO_VALUE_FOR_PARAMETER")
    }

    @Test
    fun `suppresses compiler errors if the file already failed to compile`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText("class A {\n    fun use() {\n        mistyped()\n    }\n}\n")
        synced.git("commit", "--quiet", "-am", "does not compile")

        synced.main.resolve(SOURCE).writeText("class A {\n    fun use() {\n        mistyped()\n        mistyped()\n    }\n}\n")
        hook("PostToolUse", EDIT)

        val reason = holding(hook("Stop"))

        assertThat(reason).doesNotContain("NO_VALUE_FOR_PARAMETER")
        assertThat(reason).contains("could not be completed")
    }

    @Test
    fun `the Stop hook blocks once for an unreliable baseline and counts withheld findings`() {
        sync()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        synced.git("commit", "--quiet", "-am", "broken")

        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)
        settle()
        val first = holding(hook("Stop"))
        val recorded = events.file.readLines().last()
        val second = hook("Stop")

        assertThat(edited).isEqualTo(NOTHING)
        assertThat(first).isEqualTo(
            "entangler: static analysis could not be completed for what $SOURCE held before this session changed it, so it is not " +
                "known which of the findings in it now are from this session. This prints every finding it has for it: " +
                "${home.launcher} check $SOURCE\n"
        )
        assertThat(recorded).contains(""""hold":["unanalyzed"],"analyses"""")
        assertThat(second).isEqualTo(NOTHING)
        assertThat(Report.render(events.file)).contains("findings told to the agent: 0, withheld as unreliable: 2")
    }

    @Test
    fun `an unreliable baseline does not block Stop when the file has no current findings`() {
        sync()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        synced.git("commit", "--quiet", "-am", "broken")

        synced.main.resolve(SOURCE).writeText(CLEAN)
        hook("PostToolUse", EDIT)
        settle()

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }
}
