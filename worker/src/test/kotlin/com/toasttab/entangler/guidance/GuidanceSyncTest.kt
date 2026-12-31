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
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Unwatched
import com.toasttab.entangler.builtIn
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.writeText

internal class GuidanceSyncTest : GuidanceSetup() {
    @Test
    fun `defers type resolution findings during a build script sync and tells the agent once`() {
        changeBuild()

        val edited = said(hook("PostToolUse", EDIT))
        settle()
        val later = hook("PostToolUse", SEARCH)
        letSync()
        val first = hook("PostToolUse", SEARCH)
        settle()
        val synced = first + hook("PostToolUse", SEARCH)

        assertThat(edited).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(edited).contains("it cannot be said whether $SOURCE compiles for every variant the build has. That took ")
        assertThat(edited).endsWith("This waits for it and then prints it: ${home.launcher} check $SOURCE\n")
        assertThat(edited).doesNotContain("Ignored")
        assertThat(later).isEqualTo(NOTHING)
        assertThat(synced).contains("$SOURCE\\n  3:1 detekt-tr Ignored")
        assertThat(synced).doesNotContain("a build file changed")
    }

    @Test
    fun `blocks the turn once while the build script sync is running`() {
        changeBuild()
        val hurried =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                steady,
                ticks,
            )
        hook("PostToolUse", EDIT)
        settle()
        glance()

        val held = holding(hook("Stop", guidance = hurried))
        val again = hook("Stop", ENDING_AGAIN, guidance = hurried)

        assertThat(held).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(held).endsWith(
            "Before you finish, run this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        )
        assertThat(guidance.left("s")).isEmpty()
        assertThat(again).isEqualTo(NOTHING)
    }

    @Test
    fun `a later turn ending during the same sync skips the wait`() {
        changeBuild()
        val hurried =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                steady,
                ticks,
            )
        hook("PostToolUse", EDIT)
        settle()
        glance()
        hook("Stop", guidance = hurried)

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `a later turn that edits the same file again skips waiting for the same running sync`() {
        changeBuild()
        val hurried =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                steady,
                ticks,
            )
        hook("PostToolUse", EDIT)
        settle()
        glance()
        hook("Stop", guidance = hurried)
        synced.main.resolve(SOURCE).writeText(IGNORING + "class Later\n")
        hook("PostToolUse", EDIT, guidance = hurried)

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `blocks the turn on new findings if the sync finishes as the turn ends`() {
        changeBuild()
        hook("PostToolUse", EDIT)
        go.writeText("")

        val stopped = holding(hook("Stop"))

        assertThat(stopped).isEqualTo(naming(SOURCE))
        assertThat(guidance.left("s").map { "${it.relPath} ${it.finding.line} ${it.finding.rule}" }).containsExactly("$SOURCE 3 Ignored")
    }

    @Test
    fun `checks pre-sync edits against the original content once the checkout syncs`() {
        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(hook("PostToolUse", EDIT)).isEqualTo(NOTHING)
        assertThat(go.exists()).isFalse()
        letSync()
        val stopped = hook("Stop")
        val left = guidance.left("s")

        assertThat(stopped).isEqualTo("""{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"${naming(SOURCE)}"}}""")
        assertThat(left.map { "${it.relPath} ${it.finding.line} ${it.finding.rule}" }).containsExactly("$SOURCE 3 Marked")
    }
}
