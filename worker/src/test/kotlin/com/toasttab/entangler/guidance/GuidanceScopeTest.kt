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
import com.toasttab.entangler.FAILING_GRADLE
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.log.LoggedEvent
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.io.path.readLines
import kotlin.io.path.writeText

internal class GuidanceScopeTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    private val there by lazy { linked().root }

    private fun apart(name: String, more: String = ""): String =
        hook(name, more, cwd = there)

    private fun apart(): List<String> =
        listOf(apart("PostToolUse", SEARCH), apart("UserPromptSubmit"), apart("Stop"))

    @Test
    fun `agents in other checkouts see no findings from a stopped subagent`() {
        sync()
        apart("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        settle()
        val held = holding(hook("SubagentStop", BY_A))
        hook("SubagentStop", BY_A + ENDING_AGAIN)

        assertThat(held).isEqualTo(naming(SOURCE, asserted(3)))
        assertThat(apart()).containsExactly(NOTHING, NOTHING, NOTHING)
    }

    @Test
    fun `agents in other checkouts get no warning about a stopped subagent's unanalyzed file`() {
        sync()
        apart("SessionStart")
        synced.main.resolve(SOURCE).writeText("class A { unparsed }\n")
        hook("PostToolUse", EDIT + BY_A)
        settle()
        hook("SubagentStop", BY_A + ENDING_AGAIN)

        assertThat(apart()).containsExactly(NOTHING, NOTHING, NOTHING)
    }

    @Test
    @Timeout(60)
    fun `a stopped subagent's pending analysis does not block agents in other checkouts`() {
        sync()
        apart("SessionStart")
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        marked.waiting.acquire()
        hook("SubagentStop", BY_A + ENDING_AGAIN, guidance = brief())

        val told = listOf(apart("PostToolUse", SEARCH), apart("UserPromptSubmit"), hook("Stop", guidance = brief(), cwd = there))
        gate.countDown()
        settle()

        assertThat(told).containsExactly(NOTHING, NOTHING, NOTHING)
    }

    @Test
    fun `agents in other checkouts get no warning or delay from a stopped subagent's pending sync`() {
        changeBuild()
        apart("SessionStart")
        val subagent = hook("PostToolUse", EDIT + BY_A)
        hook("SubagentStop", BY_A + ENDING_AGAIN)

        val told = apart()
        letSync()

        assertThat(subagent).contains("a build file changed, and Gradle is being asked how the build is set up now")
        assertThat(told).containsExactly(NOTHING, NOTHING, NOTHING)
    }

    @Test
    fun `agents in other checkouts get no warning about a stopped subagent's missing classes`() {
        sync()
        apart("SessionStart")
        typed.on = true
        synced.main.resolve(SOURCE).writeText(LACKING)
        hook("PostToolUse", EDIT + BY_A)
        hook("SubagentStop", BY_A + ENDING_AGAIN)
        settle()

        assertThat(apart()).containsExactly(NOTHING, NOTHING, NOTHING)
    }

    @Test
    fun `agents in other checkouts get no warning about unchecked rules in a stopped subagent's file`() {
        sync()
        apart("SessionStart")
        synced.main.resolve(SOURCE).writeText(LISTING)
        hook("PostToolUse", EDIT + BY_A)
        hook("SubagentStop", BY_A + ENDING_AGAIN)
        settle()

        assertThat(apart()).containsExactly(NOTHING, NOTHING, NOTHING)
    }

    @Test
    fun `agents in other checkouts see no Gradle configuration errors from a stopped subagent's build`() {
        sync()
        apart("SessionStart")
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val subagent = hook("PostToolUse", SEARCH + BY_A)
        hook("SubagentStop", BY_A + ENDING_AGAIN)

        val told = listOf(apart("PostToolUse", SEARCH), apart("UserPromptSubmit"))

        assertThat(subagent).contains("> Not allowed here")
        assertThat(told).containsExactly(NOTHING, NOTHING)
    }

    @Test
    fun `agents in other checkouts see no findings from a running subagent`() {
        sync()
        apart("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        settle()

        assertThat(apart()).containsExactly(NOTHING, NOTHING, NOTHING)
    }

    @Test
    fun `a change blocks Stop even if the agent only sent events from the checkout`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)

        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `event logs list checkouts the agent worked in and skip those its command merely mentioned`() {
        sync()
        hook("SessionStart")
        val named = linked().root

        hook("PostToolUse", shell("cd $there && git -C $named status") + BY_A)
        val ran = LoggedEvent.read(events.file.readLines().last())!!
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"${there.resolve(SOURCE)}","old_string":"a","new_string":"b"}""")
        val edited = LoggedEvent.read(events.file.readLines().last())!!

        assertThat(ran.worktrees).containsExactly(synced.main.toString(), there.toString())
        assertThat(edited.worktrees).containsExactly(synced.main.toString(), there.toString())
        assertThat(ran.agent).isEqualTo("a")
    }

    @Test
    fun `ignores slow checkouts mentioned only in a command at turn end`() {
        sync()
        hook("SessionStart")
        val named = visited()
        glance()
        val gate = CountDownLatch(1)
        reading = {
            if (it == named) {
                gate.await()
            }
        }

        val ended = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { hook("Stop", guidance = brief()) } }
        gate.countDown()

        assertThat(ended.getOrThrow()).isEqualTo(NOTHING)
    }

    @Test
    fun `ignores git errors at turn end for checkouts mentioned only in a command`() {
        sync()
        hook("SessionStart")
        reading = {
            if (it == there) {
                throw IOException("Too many open files")
            }
        }
        hook("PostToolUse", shell("git -C $there status"))
        guidance.settle("s")

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `a session does not own edits outside commands in a checkout it only mentioned`() {
        sync()
        hook("SessionStart")
        val named = visited()
        named.resolve(OTHER).writeText(MARKED)
        glance()

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `an agent owns edits made during its command in a checkout the command names`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", shell("python3 rewrite.py $there"))
        there.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", shell("python3 rewrite.py $there"))
        looked()

        assertThat(holding(hook("Stop"))).isEqualTo(naming(there.resolve(OTHER).toString(), asserted(2)))
    }

    @Test
    fun `a subagent running a command elsewhere cannot claim the main agent's shell edits`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", shell("cd $there && python3 rewrite.py") + BY_A)
        hook("PostToolUse", shell("cd $there && python3 rewrite.py") + BY_A)
        looked()
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()

        val ended = hook("SubagentStop", BY_A)

        assertThat(ended).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `commit warnings skip pending files in other checkouts the command merely mentions`() {
        sync()
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        marked.waiting.acquire()

        val commit = apart("PreToolUse", shell("git commit -F ${synced.main}/message"))
        gate.countDown()
        settle()

        assertThat(commit).isEqualTo(NOTHING)
    }
}
