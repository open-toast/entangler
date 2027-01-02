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
import com.toasttab.entangler.harness.NOTHING
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.io.path.writeText

internal class GuidanceCommitTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    @Timeout(60)
    fun `warns before commit or push about pending files and how to wait without blocking the command`() {
        val unfinished =
            "entangler: static analysis of $SOURCE is not finished, so what it finds is not known yet. Before you commit or push, " +
                "run this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        sync()
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        marked.waiting.acquire()

        val other = hook("PreToolUse", shell("git status"))
        val commit = said(hook("PreToolUse", shell("git add . && git commit -m done")))
        val push = said(hook("PreToolUse", shell("git push origin HEAD")))
        gate.countDown()
        settle()
        val finished = said(hook("PreToolUse", shell("git commit -m done")))
        val told = hook("PreToolUse", shell("git push origin HEAD"))

        assertThat(other).isEqualTo(NOTHING)
        assertThat(listOf(commit, push)).containsExactly(unfinished, unfinished)
        assertThat(finished).contains("3:1 detekt Marked")
        assertThat(finished).doesNotContain("is not finished")
        assertThat(told).isEqualTo(NOTHING)
    }

    @Test
    @Timeout(60)
    fun `warns the main agent about a subagent's pending file before commit`() {
        sync()
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        marked.waiting.acquire()

        val commit = said(hook("PreToolUse", shell("git commit --all -m done")))
        gate.countDown()
        settle()

        assertThat(commit).contains("static analysis of $SOURCE is not finished")
    }

    @Test
    fun `warns the main agent before commit or push about a stopped subagent's findings in that checkout`() {
        val left =
            "entangler: $SOURCE, which another agent of this session changed, has static-analysis findings that were told to that " +
                "agent and are still there. A commit takes it as it is. This prints the findings: ${home.launcher} check $SOURCE\n"
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        settle()
        hook("SubagentStop", BY_A + ENDING_AGAIN)

        val other = hook("PreToolUse", shell("git status"))
        val commit = said(hook("PreToolUse", shell("git commit --all -m done")))
        val push = said(hook("PreToolUse", shell("git push origin HEAD")))

        assertThat(other).isEqualTo(NOTHING)
        assertThat(listOf(commit, push)).containsExactly(left, left)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `a committing subagent gets no warning about other agents' files`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        settle()

        val commit = hook("PreToolUse", shell("git commit --all -m done") + BY_A)

        assertThat(commit).doesNotContain("another agent")
    }
}
