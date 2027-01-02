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
import com.toasttab.entangler.Settings
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.parseObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import kotlin.io.path.readLines
import kotlin.io.path.writeText

internal class GuidanceSubagentTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    fun `no other agent sees analysis gaps from a subagent's second Stop`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText("class A { unparsed }\n")
        hook("PostToolUse", EDIT + BY_A)
        settle()

        val ended = hook("SubagentStop", BY_A + ENDING_AGAIN)
        val entry = events.file.readLines().last()

        assertThat(ended).isEqualTo(NOTHING)
        assertThat(entry).contains(""""held":true,"""")
        assertThat(entry).doesNotContain("carried")
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `reports findings to the subagent without notifying the main agent`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT + BY_A)
        settle()

        val own = hook("PostToolUse", SEARCH)
        val subagent = edited + hook("PostToolUse", SEARCH + BY_A)

        assertThat(own).isEqualTo(NOTHING)
        assertThat(subagent).contains("3:1 detekt Marked")
        assertThat(parseObject(events.file.readLines().last())!!.str("agent")).isEqualTo("a")
    }

    @Test
    fun `plans the event file on the calling thread and other session files in that checkout off-thread`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT + BY_B)
        synced.main.resolve(SOURCE).writeText(AFTER)
        settle()
        marked.plans.clear()

        hook("PostToolUse", EDIT + BY_A)
        settle()

        val here = marked.plans.filter { it.second === Thread.currentThread() }.map { it.first }.distinct()
        val elsewhere = marked.plans.filter { it.second !== Thread.currentThread() }.map { it.first }.distinct()
        assertThat(here).containsExactly(synced.main.resolve(SOURCE))
        assertThat(elsewhere).containsExactly(synced.main.resolve(OTHER))
    }

    @Test
    fun `edits in one checkout skip replanning in the session's other checkouts`() {
        sync()
        val there = linked().root.resolve(SOURCE)
        there.writeText(AFTER)
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"$there","old_string":"a","new_string":"b"}""" + BY_A)
        settle()
        marked.plans.clear()
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PostToolUse", CALLER_EDIT + BY_B)
        settle()

        assertThat(marked.plans.map { it.first }.distinct()).containsExactly(synced.main.resolve(OTHER))
    }

    @Test
    @Timeout(60)
    fun `answers the main agent while a subagent waits for analysis of its file before exiting`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        settle()
        synced.main.resolve(SOURCE).writeText(LONGER)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("SubagentStop", BY_A) }
        marked.waiting.acquire()

        val own = hook("PostToolUse", SEARCH)
        val answered = ended.isDone
        gate.countDown()

        assertThat(own).isEqualTo(NOTHING)
        assertThat(answered).isFalse()
        assertThat(holding(ended.join())).isEqualTo(naming(SOURCE, asserted(3), asserted(4)))
    }

    @Test
    @Timeout(60)
    fun `answers a no-op subagent tool call while turn end waits for the main agent's file plan`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "other")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        synced.main.resolve(SOURCE).writeText(LONGER)
        val gate = CountDownLatch(1)
        marked.planning = gate
        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.held.acquire()

        val searched = hook("PostToolUse", SEARCH + BY_A)
        val read = hook("PostToolUse", ""","tool_name":"Read","tool_input":{"file_path":"${synced.main.resolve(OTHER)}"}""" + BY_A)
        val answered = ended.isDone
        gate.countDown()

        assertThat(listOf(searched, read)).containsExactly(NOTHING, NOTHING)
        assertThat(answered).isFalse()
        assertThat(holding(ended.join())).isEqualTo(naming(SOURCE, asserted(3), asserted(4)))
        settle()
        assertThat(marked.plans.filter { it.first == synced.main.resolve(OTHER) }.map { it.second }).doesNotContain(Thread.currentThread())
        assertThat(marked.plans.map { it.first }).contains(synced.main.resolve(OTHER))
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `answers another agent's tool call and edit to a different file while the first edit awaits a plan`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        synced.main.resolve(OTHER).writeText(MARKED)
        val gate = CountDownLatch(1)
        marked.planning = gate
        val edited = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT + BY_A) }
        marked.held.acquire()
        marked.planning = null

        val searched = hook("PostToolUse", SEARCH + BY_B)
        hook("PostToolUse", CALLER_EDIT + BY_B)
        val answered = edited.isDone
        gate.countDown()
        edited.join()
        settle()

        assertThat(searched).isEqualTo(NOTHING)
        assertThat(answered).isFalse()
        assertThat(holding(hook("SubagentStop", BY_A))).isEqualTo(naming(SOURCE, asserted(3)))
        assertThat(holding(hook("SubagentStop", BY_B))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `plans a file on one thread and reports it unfinished if turn end cannot wait for the plan`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.planning = gate
        val edited = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT) }
        marked.held.acquire()
        marked.planning = null

        val early = holding(hook("Stop", guidance = brief()))
        val planners = marked.plans.map { it.second }.distinct()
        gate.countDown()
        edited.join()
        settle()

        assertThat(early).startsWith("entangler: static analysis of $SOURCE is not finished")
        assertThat(planners).hasSize(1)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `the pre-edit event skips waiting for planning and sets the baseline for the edit`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.planning = gate

        val before = hook("PreToolUse", PROPOSAL + BY_A)
        val searched = hook("PostToolUse", SEARCH + BY_B)
        gate.countDown()
        settle()
        val planned = marked.plans.toList()
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", EDIT + BY_A)
        settle()

        assertThat(listOf(before, searched)).containsExactly(NOTHING, NOTHING)
        assertThat(planned.map { it.first }.distinct()).containsExactly(synced.main.resolve(SOURCE))
        assertThat(planned.map { it.second }).doesNotContain(Thread.currentThread())
        assertThat(holding(hook("SubagentStop", BY_A))).isEqualTo(naming(SOURCE, asserted(4)))
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `returns without waiting if a file with pending findings changed and reports fresh findings later`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(SOURCE).writeText(LONGER)
        val gate = CountDownLatch(1)
        marked.planning = gate

        val searched = hook("PostToolUse", SEARCH)
        gate.countDown()
        settle()
        val told = said(hook("PostToolUse", SEARCH))

        assertThat(searched).isEqualTo(NOTHING)
        assertThat(lines(told)).containsExactly(3, 4)
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `a second agent editing a file during planning takes it over and keeps the original baseline`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.planning = gate
        val first = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT + BY_A) }
        marked.held.acquire()
        marked.planning = null
        synced.main.resolve(SOURCE).writeText(LONGER)

        hook("PostToolUse", EDIT + BY_B)
        val answered = first.isDone
        gate.countDown()
        val told = first.join()
        settle()

        assertThat(answered).isFalse()
        assertThat(told).isEqualTo(NOTHING)
        assertThat(hook("SubagentStop", BY_A)).isEqualTo(NOTHING)
        assertThat(holding(hook("SubagentStop", BY_B))).isEqualTo(naming(SOURCE, asserted(3), asserted(4)))
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `answers a second edit while the first is still being planned and waits for both at turn end`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        synced.main.resolve(OTHER).writeText(MARKED)
        val gate = CountDownLatch(1)
        marked.planning = gate
        val first = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT) }
        marked.held.acquire()
        marked.planning = null

        hook("PostToolUse", CALLER_EDIT)
        val answered = first.isDone
        gate.countDown()
        first.join()
        settle()

        assertThat(answered).isFalse()
        assertThat(held()).isEqualTo("$SOURCE\n  ${asserted(3)}\n$OTHER\n  ${asserted(2)}\n")
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `defers new findings until git finishes reading the file's contents before the first edit`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        val git = CountDownLatch(1)
        tracing = git
        val first = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT) }
        traced.acquire()
        tracing = null

        val second = hook("PostToolUse", EDIT)
        scheduler.settle()
        val searched = hook("PostToolUse", SEARCH)
        val answered = first.isDone
        git.countDown()
        val told = listOf(first.join())
        settle()

        assertThat(listOf(second, searched)).containsExactly(NOTHING, NOTHING)
        assertThat(answered).isFalse()
        assertThat((told + hook("PostToolUse", SEARCH)).filter { it != NOTHING }.flatMap { lines(said(it)) }).containsExactly(3)
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `defers new findings until planning finishes for the file's contents before the first edit`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        val git = CountDownLatch(1)
        tracing = git
        val first = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT) }
        traced.acquire()
        tracing = null
        hook("PostToolUse", EDIT)
        scheduler.settle()
        val gate = CountDownLatch(1)
        marked.planning = gate
        git.countDown()
        marked.held.acquire()
        marked.planning = null

        val searched = hook("PostToolUse", SEARCH)
        val answered = first.isDone
        gate.countDown()
        val told = listOf(first.join())
        settle()

        assertThat(searched).isEqualTo(NOTHING)
        assertThat(answered).isFalse()
        assertThat((told + hook("PostToolUse", SEARCH)).filter { it != NOTHING }.flatMap { lines(said(it)) }).containsExactly(3)
    }

    @Test
    fun `blocks the turn for the main agent's files but skips files owned by active subagents`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)

        val alone = hook("Stop")
        val listed = hook("Stop", ""","background_tasks":[{"id":"a","type":"subagent","status":"running"}]""")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)

        assertThat(alone).isEqualTo(NOTHING)
        assertThat(listed).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `blocks a subagent once for its own files`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)

        val first = hook("SubagentStop", BY_A)
        val second = hook("SubagentStop", BY_A + ENDING_AGAIN)

        assertThat(holding(first)).isEqualTo(naming(SOURCE, asserted(3)))
        assertThat(second).isEqualTo(NOTHING)
    }

    @Test
    fun `the main agent sees no remaining findings from a stopped subagent`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT + BY_A)
        settle()
        assertThat(edited + hook("PostToolUse", SEARCH + BY_A)).contains("3:1 detekt Marked")
        assertThat(holding(hook("SubagentStop", BY_A))).isNotNull()
        hook("SubagentStop", BY_A + ENDING_AGAIN)

        assertThat(listOf(hook("PostToolUse", SEARCH), hook("PostToolUse", SEARCH))).containsExactly(NOTHING, NOTHING)
    }

    @Test
    fun `a stopped subagent's remaining findings do not block the main turn`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        val running = hook("Stop")

        hook("SubagentStop", BY_A + ENDING_AGAIN)

        assertThat(listOf(running, hook("Stop"))).containsExactly(NOTHING, NOTHING)
    }

    @Test
    fun `a resumed subagent's dependency edit rechecks its old file and blocks that subagent from stopping`() {
        typed.on = true
        typed.beside = synced.main.resolve(OTHER)
        synced.main.resolve(OTHER).writeText("// lenient\n")
        synced.main.resolve(SOURCE).writeText(IGNORING)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "lenient")
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(SOURCE).writeText("$IGNORING\n")
        hook("PostToolUse", SHELL + BY_A)
        looked()
        val stopped = hook("SubagentStop", BY_A)
        val before = hook("Stop")

        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(CLEAN)
        hook("PostToolUse", SHELL + BY_A)
        looked()
        val turn = hook("Stop")
        val after = holding(hook("SubagentStop", BY_A))

        assertThat(listOf(stopped, before, turn)).containsExactly(NOTHING, NOTHING, NOTHING)
        assertThat(after).isEqualTo(unplaced(1, SOURCE, "3:1 detekt-tr Ignored: ignores what the call returns"))
    }

    @Test
    fun `a resumed subagent blocks again on its previous files`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        val first = holding(hook("SubagentStop", BY_A))
        hook("SubagentStop", BY_A + ENDING_AGAIN)
        val between = hook("Stop")

        hook("PostToolUse", SEARCH + BY_A)
        val turn = hook("Stop", ""","background_tasks":[{"id":"a","type":"subagent","status":"running"}]""")
        val again = holding(hook("SubagentStop", BY_A))

        assertThat(listOf(between, turn)).containsExactly(NOTHING, NOTHING)
        assertThat(listOf(first, again)).containsExactly(naming(SOURCE, asserted(3)), naming(SOURCE, asserted(3)))
    }

    @Test
    fun `editing a stopped subagent's file makes the main agent its owner`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT + BY_A)
        hook("SubagentStop", BY_A + ENDING_AGAIN)
        synced.main.resolve(OTHER).writeText("$MARKED\n")
        hook("PostToolUse", CALLER_EDIT)

        val turn = holding(hook("Stop", ""","background_tasks":[{"id":"a","type":"subagent","status":"running"}]"""))

        assertThat(turn).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `the main agent takes over a stopped subagent's file when its shell command rewrites it`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        hook("SubagentStop", BY_A + ENDING_AGAIN)
        val left = hook("Stop")
        hook("PreToolUse", SHELL)
        synced.main.resolve(SOURCE).writeText("$AFTER\n")
        hook("PostToolUse", SHELL)
        looked()

        assertThat(left).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `a subagent's files stop blocking the turn when it leaves the running list`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)

        val turn = hook("Stop", ""","background_tasks":[]""")

        assertThat(turn).isEqualTo(NOTHING)
        assertThat(events.file.readLines().last()).contains(""""released":["a"]""")
    }

    @Test
    fun `each file blocks its subagent but neither blocks the main turn after both stop`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT + BY_B)

        val first = holding(hook("SubagentStop", BY_A))
        hook("SubagentStop", BY_A + ENDING_AGAIN)
        val between = hook("Stop")
        val second = holding(hook("SubagentStop", BY_B))
        hook("SubagentStop", BY_B + ENDING_AGAIN)

        assertThat(first).isEqualTo(naming(SOURCE, asserted(3)))
        assertThat(second).isEqualTo(naming(OTHER, asserted(2)))
        assertThat(listOf(between, hook("Stop"))).containsExactly(NOTHING, NOTHING)
    }

    @Test
    fun `attributes shell edits to the subagent that ran the command`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL + BY_A)
        looked()

        val own = hook("Stop")
        val told = said(hook("PreToolUse", SHELL + BY_A))

        assertThat(own).isEqualTo(NOTHING)
        assertThat(told).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(holding(hook("SubagentStop", BY_A))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `a subagent takes ownership of the parent agent's file when its shell command edits it`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(CLEAN)
        hook("PostToolUse", EDIT.replace(SOURCE, OTHER))
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL + BY_A)
        looked()

        val own = hook("Stop")
        val told = said(hook("PreToolUse", SHELL + BY_A))

        assertThat(own).isEqualTo(NOTHING)
        assertThat(told).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    fun `main agent keeps ownership when a subagent's shell command leaves its edit unchanged`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        hook("PreToolUse", SHELL + BY_A)
        hook("PostToolUse", SHELL + BY_A)
        looked()

        val own = holding(hook("Stop"))
        val ended = hook("SubagentStop", BY_A)

        assertThat(own).isEqualTo(naming(SOURCE, asserted(3)))
        assertThat(ended).isEqualTo(NOTHING)
    }

    @Test
    fun `a subagent owns files its shell command edits in another checkout of the same session`() {
        sync()
        hook("SessionStart")
        val there = linked().root
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"${there.resolve(SOURCE)}","old_string":"a","new_string":"b"}""")
        hook("PreToolUse", shell("cd $there && python3 rewrite.py") + BY_A)
        there.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", shell("cd $there && python3 rewrite.py") + BY_A)
        looked()

        val own = hook("Stop")
        val held = hook("SubagentStop", BY_A)

        assertThat(own).isEqualTo(NOTHING)
        assertThat(held).contains(OTHER)
    }

    @Test
    fun `the main agent owns edits in its exclusive checkout while a subagent runs a command elsewhere`() {
        sync()
        hook("SessionStart")
        val there = linked().root
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"${there.resolve(SOURCE)}","old_string":"a","new_string":"b"}""")
        hook("PreToolUse", SHELL + BY_A)
        there.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL + BY_A)
        hook("PostToolUse", shell("cd $there && git status"))
        looked()

        val ended = hook("SubagentStop", BY_A)
        val own = holding(hook("Stop"))

        assertThat(ended).isEqualTo(NOTHING)
        assertThat(own).contains(OTHER)
    }

    @Test
    fun `at turn end a subagent owns edits from its still-running shell command`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SEARCH)

        val own = hook("Stop")
        hook("PostToolUse", SHELL + BY_A)

        assertThat(own).isEqualTo(NOTHING)
        assertThat(holding(hook("SubagentStop", BY_A))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `the main agent owns its shell edits after the subagent's command finishes`() {
        sync()
        hook("SessionStart")
        hook("PostToolUse", SHELL + BY_A)
        looked()
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(hook("SubagentStop", BY_A)).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `assigns a change during a subagent run to the subagent unless the main agent's command wrote it`() {
        sync()
        hook("SessionStart")
        hook("PostToolUse", SEARCH + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)

        val own = hook("Stop")
        settle()
        val held = holding(hook("SubagentStop", BY_A))

        assertThat(own).isEqualTo(NOTHING)
        assertThat(held).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `the main agent skips out-of-scope edits if its command neither ran in nor named that checkout`() {
        sync()
        hook("SessionStart")
        val there = visited()
        hook("PostToolUse", SEARCH + BY_A)
        hook("PreToolUse", SHELL)
        there.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        hook("PostToolUse", shell("git -C $there status"))
        looked()

        val own = hook("Stop")
        val ended = hook("SubagentStop", BY_A)

        assertThat(listOf(own, ended)).containsExactly(NOTHING, NOTHING)
    }

    @Test
    fun `waits while two subagents run and assigns the change to the last one to stop`() {
        sync()
        hook("SessionStart")
        hook("PostToolUse", SEARCH + BY_A)
        hook("PostToolUse", SEARCH + BY_B)
        synced.main.resolve(OTHER).writeText(MARKED)

        val own = hook("Stop")
        settle()
        val first = hook("SubagentStop", BY_A)
        val last = holding(hook("SubagentStop", BY_B))

        assertThat(listOf(own, first)).containsExactly(NOTHING, NOTHING)
        assertThat(last).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `edits outside commands during a subagent run stay with the subagent after it stops`() {
        sync()
        hook("SessionStart")
        hook("PostToolUse", SEARCH + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)

        val own = hook("Stop")
        settle()
        val ended = hook("SubagentStop", BY_A + ENDING_AGAIN)
        val after = hook("Stop")
        hook("PostToolUse", SEARCH + BY_A)

        assertThat(listOf(own, ended, after)).containsExactly(NOTHING, NOTHING, NOTHING)
        assertThat(holding(hook("SubagentStop", BY_A))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `reports unchecked rules once per affected agent even after the subagent stops`() {
        sync()
        synced.main.resolve(SOURCE).writeText(LISTING)
        val edited = hook("PostToolUse", EDIT + BY_A)
        settle()
        val subagent = edited + hook("PostToolUse", SEARCH + BY_A)
        val between = hook("UserPromptSubmit")
        synced.main.resolve(OTHER).writeText(LISTING)
        val second = hook("PostToolUse", CALLER_EDIT)
        settle()
        val own = second + hook("PostToolUse", SEARCH)
        val repeated = hook("PostToolUse", SEARCH + BY_A) + hook("PostToolUse", SEARCH)
        hook("SubagentStop", BY_A)
        settle()
        val after = hook("PostToolUse", SEARCH) + hook("PostToolUse", SEARCH)

        assertThat(subagent.split("cannot check ListsFiles, WalksFiles in app")).hasSize(2)
        assertThat(between).doesNotContain("cannot check")
        assertThat(own.split("cannot check ListsFiles, WalksFiles in app")).hasSize(2)
        assertThat(repeated).doesNotContain("cannot check")
        assertThat(after).doesNotContain("cannot check")
    }

    @Test
    fun `reports Gradle configuration errors once per agent that edited the build's files`() {
        sync()
        hook("SessionStart")
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val unchanged = hook("PostToolUse", SEARCH)
        val subagent = hook("PostToolUse", SEARCH + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        val edited = hook("PostToolUse", CALLER_EDIT)
        wirings.settle(synced.worktree, OTHER, SYNC_LIMIT)
        val own = edited + hook("PostToolUse", SEARCH)
        val again = hook("PostToolUse", SEARCH + BY_A) + hook("PostToolUse", SEARCH)

        assertThat(unchanged).doesNotContain("Gradle cannot configure")
        assertThat(subagent.split("> Not allowed here")).hasSize(2)
        assertThat(own.split("> Not allowed here")).hasSize(2)
        assertThat(again).doesNotContain("Gradle cannot configure")
    }

    @Test
    fun `tells each agent once if its files need a sync`() {
        changeBuild()
        val subagent = hook("PostToolUse", EDIT + BY_A)
        synced.main.resolve(OTHER).writeText(IGNORING)
        val own = hook("PostToolUse", CALLER_EDIT)
        val again = hook("PostToolUse", SEARCH + BY_A) + hook("PostToolUse", SEARCH)
        letSync()

        assertThat(subagent).contains("a build file changed, and Gradle is being asked how the build is set up now")
        assertThat(own).contains("a build file changed, and Gradle is being asked how the build is set up now")
        assertThat(own).contains(OTHER)
        assertThat(again).doesNotContain("a build file changed")
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `an unread concurrent reply does not repeat another agent's pending sync notice`() {
        changeBuild()
        val gate = CountDownLatch(1)
        marked.planning = gate
        val unread = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT + BY_A, guidance = late(Duration.ofSeconds(6))) }
        marked.held.acquire()
        marked.planning = null
        synced.main.resolve(OTHER).writeText(IGNORING)

        val told = hook("PostToolUse", CALLER_EDIT + BY_B)
        gate.countDown()
        unread.join()
        val again = hook("PostToolUse", SEARCH + BY_B)
        val next = hook("PostToolUse", SEARCH + BY_A)
        letSync()

        assertThat(told).contains("a build file changed, and Gradle is being asked how the build is set up now")
        assertThat(again).doesNotContain("a build file changed")
        assertThat(next).contains("a build file changed, and Gradle is being asked how the build is set up now")
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `an unread concurrent subagent reply does not make turn end wait for the same sync again`() {
        changeBuild()
        synced.main.resolve(OTHER).writeText(IGNORING)
        hook("PostToolUse", CALLER_EDIT)
        settle()
        glance()
        val gate = CountDownLatch(1)
        marked.planning = gate
        val unread = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT + BY_A, guidance = late(Duration.ofSeconds(6))) }
        marked.held.acquire()
        marked.planning = null
        hook("Stop", guidance = brief())
        gate.countDown()
        unread.join()

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `ending a subagent does not make turn end wait for the same sync again`() {
        changeBuild()
        synced.main.resolve(OTHER).writeText(IGNORING)
        hook("PostToolUse", CALLER_EDIT)
        settle()
        glance()
        hook("Stop", guidance = brief())
        hook("SubagentStop", BY_A)

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `an unread concurrent reply does not repeat findings already sent to the file's new owner`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        settle()
        synced.main.resolve(SOURCE).writeText(LONGER)
        val gate = CountDownLatch(1)
        marked.planning = gate
        val unread = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT + BY_A, guidance = late(Duration.ofSeconds(6))) }
        marked.held.acquire()
        marked.planning = null
        synced.main.resolve(SOURCE).writeText(LACKING)
        val edited = hook("PostToolUse", EDIT + BY_B)
        scheduler.settle()

        val told = edited + hook("PostToolUse", SEARCH + BY_B)
        gate.countDown()
        unread.join()
        settle()
        val again = hook("PostToolUse", SEARCH + BY_B)

        assertThat(told).contains("$SOURCE uses classes that no worktree of this repository has built")
        assertThat(again).doesNotContain("uses classes that no worktree")
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `an unread concurrent reply does not repeat another agent's notice about unchecked rules`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(LISTING)
        hook("PostToolUse", SHELL)
        looked()
        hook("Stop")
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.planning = gate
        val unread = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT + BY_A, guidance = late(Duration.ofSeconds(6))) }
        marked.held.acquire()
        marked.planning = null

        val told = hook("PostToolUse", SEARCH)
        gate.countDown()
        unread.join()
        val again = hook("PostToolUse", SEARCH)

        assertThat(told).contains("cannot check ListsFiles, WalksFiles in app")
        assertThat(again).doesNotContain("cannot check")
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `discarding a concurrent reply from the same agent does not repeat a delivered sync notice`() {
        changeBuild()
        val gate = CountDownLatch(1)
        marked.planning = gate
        val unread = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT, guidance = late(Duration.ofSeconds(6))) }
        marked.held.acquire()
        marked.planning = null
        synced.main.resolve(OTHER).writeText(IGNORING)

        val told = hook("PostToolUse", CALLER_EDIT)
        gate.countDown()
        unread.join()
        val again = hook("PostToolUse", SEARCH)
        letSync()

        assertThat(told).contains("a build file changed, and Gradle is being asked how the build is set up now")
        assertThat(again).doesNotContain("a build file changed")
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `discarding the agent's concurrent tool reply does not make turn end wait for the same sync again`() {
        changeBuild()
        synced.main.resolve(OTHER).writeText(IGNORING)
        hook("PostToolUse", CALLER_EDIT)
        settle()
        glance()
        val gate = CountDownLatch(1)
        marked.planning = gate
        val unread = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT, guidance = late(Duration.ofSeconds(6))) }
        marked.held.acquire()
        marked.planning = null
        hook("Stop", guidance = brief())
        gate.countDown()
        unread.join()

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `an unread turn end reply does not count a sync wait but the next delivered wait counts`() {
        changeBuild()
        hook("PostToolUse", EDIT)
        settle()
        glance()
        val hasty = Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "1000"))

        hook("Stop", guidance = late(Duration.ofMinutes(2), hasty))
        val unread = sessions.get("s").awaited[null]
        hook("Stop", guidance = brief())
        val read = sessions.get("s").awaited[null]
        letSync()

        assertThat(unread).isEmpty()
        assertThat(read).hasSize(1)
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `discarding a concurrent reply from the same agent does not repeat a warning about unchecked rules`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(LISTING)
        hook("PostToolUse", SHELL)
        looked()
        hook("Stop")
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.planning = gate
        val unread = CompletableFuture.supplyAsync { hook("PostToolUse", EDIT, guidance = late(Duration.ofSeconds(6))) }
        marked.held.acquire()
        marked.planning = null

        val told = hook("PostToolUse", SEARCH)
        gate.countDown()
        unread.join()
        val again = hook("PostToolUse", SEARCH)

        assertThat(told).contains("cannot check ListsFiles, WalksFiles in app")
        assertThat(again).doesNotContain("cannot check")
    }

    @Test
    fun `reports analyzer findings once per agent requesting the corresponding Gradle tasks`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)

        val subagent = said(hook("PreToolUse", GRADLE + BY_A))
        val own = said(hook("PreToolUse", GRADLE))
        val again = hook("PreToolUse", GRADLE + BY_A) + hook("PreToolUse", GRADLE)

        assertThat(subagent).contains("$SOURCE\n  3:1 detekt Marked")
        assertThat(own).contains("$SOURCE\n  3:1 detekt Marked")
        assertThat(again).doesNotContain("3:1 detekt Marked")
    }
}
