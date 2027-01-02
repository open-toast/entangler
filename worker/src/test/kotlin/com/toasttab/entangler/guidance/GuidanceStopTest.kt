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
import com.toasttab.entangler.SPANS
import com.toasttab.entangler.USER_HOME
import com.toasttab.entangler.Unwatched
import com.toasttab.entangler.analyzer.api.int
import com.toasttab.entangler.builtIn
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText

internal class GuidanceStopTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    @Timeout(60)
    fun `findings do not block the end of a turn if the file is deleted during analysis`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)
        settle()
        val told = edited + hook("UserPromptSubmit")
        synced.main.resolve(SOURCE).writeText("$AFTER\n")
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.waiting.acquire()

        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(ended.join()).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.int("unresolved")).isEqualTo(0)
    }

    @Test
    @Timeout(60)
    fun `an inconclusive result does not block the end of a turn if the file is deleted during analysis`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.waiting.acquire()

        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()

        assertThat(ended.join()).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.int("unanalyzed")).isEqualTo(0)
    }

    @Test
    @Timeout(60)
    fun `deleting a file during analysis lets the subagent stop`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT + BY_A)
        settle()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("SubagentStop", BY_A) }
        marked.waiting.acquire()

        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()

        assertThat(ended.join()).isEqualTo(NOTHING)
    }

    @Test
    fun `an inconclusive result lets the turn end during a git rewrite but blocks it after git finishes`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        val lock = synced.main.resolve(".git/index.lock")
        lock.writeText("")

        val during = hook("Stop")
        val recorded = parseObject(events.file.readLines().last())!!.int("unanalyzed")
        lock.deleteExisting()
        val after = holding(hook("Stop"))

        assertThat(during).isEqualTo(NOTHING)
        assertThat(recorded).isEqualTo(1)
        assertThat(after).startsWith("entangler: static analysis could not be completed here for ")
        assertThat(after).contains(SOURCE)
    }

    @Test
    fun `rereads a file skipped at turn end on the first event after git finishes rewriting the checkout`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        val lock = synced.main.resolve(".git/index.lock")
        lock.writeText("")
        hook("Stop")
        settle()
        synced.main.resolve(SOURCE).writeText(AFTER)
        marked.plans.clear()

        hook("UserPromptSubmit")
        settle()
        val during = marked.plans.map { it.first }
        lock.deleteExisting()
        hook("UserPromptSubmit")
        settle()

        assertThat(during).isEmpty()
        assertThat(marked.plans.map { it.first }).contains(synced.main.resolve(SOURCE))
        assertThat(hook("UserPromptSubmit")).contains("3:1 detekt Marked")
    }

    @Test
    fun `an inconclusive result blocks the next turn from ending even if git still holds the lock`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        synced.main.resolve(".git/index.lock").writeText("")
        hook("Stop")

        assertThat(holding(hook("Stop"))).contains("could not be completed")
    }

    @Test
    fun `stays silent on the second stop attempt and reports pending findings at the next prompt`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)

        assertThat(hook("Stop", ENDING_AGAIN)).isEqualTo(NOTHING)
        settle()

        assertThat(edited + hook("UserPromptSubmit")).contains("3:1 detekt Marked")
    }

    @Test
    fun `a second Stop checks for new analysis gaps and reports them at the next prompt`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        val first = holding(hook("Stop"))
        synced.main.resolve(SOURCE).writeText("class A { unparsed }\n")
        hook("PostToolUse", EDIT)
        settle()

        val second = hook("Stop", ENDING_AGAIN)
        val entry = events.file.readLines().last()
        val prompted = said(hook("UserPromptSubmit"))
        val told = events.file.readLines().last()
        val third = hook("Stop")

        assertThat(first).isEqualTo(naming(SOURCE, asserted(3)))
        assertThat(second).isEqualTo(NOTHING)
        assertThat(parseObject(entry)!!.int("unanalyzed")).isEqualTo(1)
        assertThat(entry).contains(""""blocked":false,"""")
        assertThat(entry).contains(""""heard":true,"held":true,"carried":["unanalyzed"],"analyses"""")
        assertThat(prompted).startsWith("entangler: static analysis could not be completed here for $SOURCE: could not parse it.")
        assertThat(told).contains(""""notices":["unanalyzed"],"analyses"""")
        assertThat(third).isEqualTo(NOTHING)
    }

    @Test
    @Timeout(60)
    fun `the next prompt reports analysis that timed out at the second Stop if still pending`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop")
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(SOURCE).writeText("$BEFORE// more\n")
        hook("PostToolUse", EDIT)
        marked.waiting.acquire()

        val second = planned(brief(), ENDING_AGAIN)
        val entry = events.file.readLines().last()
        val prompted = said(hook("UserPromptSubmit"))
        val again = hook("UserPromptSubmit")
        gate.countDown()

        assertThat(second).isEqualTo(NOTHING)
        assertThat(entry).contains(""""pending":1,"""")
        assertThat(entry).contains(""""held":true,"carried":["unfinished"],"""")
        assertThat(prompted).isEqualTo(
            "entangler: static analysis of $SOURCE is not finished, so what it finds is not known yet. Before you finish, run " +
                "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        )
        assertThat(again).isEqualTo(NOTHING)
    }

    @Test
    @Timeout(60)
    fun `the next prompt shows findings without a timeout warning if analysis finished after the second Stop`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop")
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", EDIT)
        marked.waiting.acquire()

        val second = hook("Stop", ENDING_AGAIN, guidance = brief())
        gate.countDown()
        settle()
        val prompted = said(hook("UserPromptSubmit"))

        assertThat(second).isEqualTo(NOTHING)
        assertThat(prompted).contains("4:1 detekt Marked")
        assertThat(prompted).doesNotContain("is not finished")
    }

    @Test
    @Timeout(60)
    fun `a second Stop lets a previously reported unfinished file pass and logs its status`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.gate = gate
        hook("PostToolUse", EDIT)
        marked.waiting.acquire()
        peek()

        val first = holding(planned(brief()))
        val second = planned(brief(), ENDING_AGAIN)
        val entry = parseObject(events.file.readLines().last())!!
        gate.countDown()
        settle()
        val prompted = said(hook("UserPromptSubmit"))

        assertThat(first).contains("static analysis of $SOURCE is not finished")
        assertThat(second).isEqualTo(NOTHING)
        assertThat(entry.int("pending")).isEqualTo(1)
        assertThat(entry.int("unfinished")).isEqualTo(1)
        assertThat(entry.int("unresolved")).isEqualTo(0)
        assertThat(prompted).contains("3:1 detekt Marked")
    }

    @Test
    fun `an unresolved finding blocks once per turn and appears in each block log even if already reported`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        hook("UserPromptSubmit")
        val listing = """"shown":[{"file":"$SOURCE","analyzer":"detekt","rule":"Marked","line":3}]"""

        val first = holding(hook("Stop"))
        val held = events.file.readLines().last()
        val again = hook("Stop", ENDING_AGAIN)
        val passed = events.file.readLines().last()
        hook("UserPromptSubmit")
        val next = holding(hook("Stop"))
        val later = events.file.readLines().last()

        assertThat(first).isEqualTo(naming(SOURCE, asserted(3)))
        assertThat(held).contains(""""told":[],$listing""")
        assertThat(again).isEqualTo(NOTHING)
        assertThat(passed).doesNotContain("shown")
        assertThat(next).isEqualTo(first)
        assertThat(later).contains(listing)
    }

    @Test
    fun `reports a fixed finding again if it returns`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        hook("Stop")
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        assertThat(hook("Stop")).isEqualTo(NOTHING)

        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(said(hook("PostToolUse", EDIT))).contains("3:1 detekt Marked")
    }

    @Test
    fun `skips wiring at turn end for checkouts the session never edited`() {
        sync()
        hook("SessionStart")
        val there = visited()
        logic.changed(there)
        val gate = CountDownLatch(1)
        logic.covering = {
            if (there in it) {
                gate.await()
            }
        }

        val ended = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { hook("Stop") } }
        gate.countDown()

        assertThat(ended.getOrThrow()).isEqualTo(NOTHING)
    }

    @Test
    fun `turn end times out on slow git queries, names the checkouts and processes them later`() {
        sync()
        hook("SessionStart")
        val slow = listOf(worked(), worked())
        glance()
        slow.first().resolve(OTHER).writeText(MARKED)
        val gate = CountDownLatch(1)
        reading = {
            if (it in slow) {
                gate.await()
            }
        }

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop", guidance = brief())) } }
        gate.countDown()
        looked()

        assertThat(held.getOrThrow()).isEqualTo(unread(slow[0], slow[1]))
        assertThat(holding(hook("Stop"))).isEqualTo(naming(slow.first().resolve(OTHER).toString(), asserted(2)))
    }

    @Test
    fun `the next prompt names a checkout still unreadable after the second Stop`() {
        sync()
        hook("SessionStart")
        val there = worked()
        glance()
        val gate = CountDownLatch(1)
        reading = {
            if (it == there) {
                gate.await()
            }
        }

        val ended = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { hook("Stop", ENDING_AGAIN, guidance = brief()) } }
        val entry = events.file.readLines().last()
        val prompted = runCatching { said(hook("UserPromptSubmit", guidance = brief())) }
        gate.countDown()
        looked()

        assertThat(ended.getOrThrow()).isEqualTo(NOTHING)
        assertThat(entry).contains(""""held":true,"carried":["unread"],"""")
        assertThat(prompted.getOrThrow()).isEqualTo(unread(there))
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `turn end names checkouts whose wiring timed out and processes them later`() {
        sync()
        hook("SessionStart")
        val there = worked()
        glance()
        there.resolve(OTHER).writeText(MARKED)
        logic.changed(there)
        val gate = CountDownLatch(1)
        logic.covering = {
            if (there in it) {
                gate.await()
            }
        }

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop", guidance = brief())) } }
        gate.countDown()
        looked()

        assertThat(held.getOrThrow()).isEqualTo(unread(there))
        assertThat(holding(hook("Stop"))).isEqualTo(naming(there.resolve(OTHER).toString(), asserted(2)))
    }

    @Test
    fun `turn end blocked by findings also names the unreadable checkout`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        val there = worked()
        glance()
        val gate = CountDownLatch(1)
        reading = {
            if (it == there) {
                gate.await()
            }
        }

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop", guidance = brief())) } }
        gate.countDown()

        assertThat(held.getOrThrow()).isEqualTo(naming(SOURCE, asserted(3)) + unread(there))
    }

    @Test
    fun `blocks turn end immediately if the previous sync took longer than the remaining time`() {
        lasting = Duration.ofMinutes(10)
        changeBuild()
        lasting = Duration.ZERO
        hook("PostToolUse", EDIT)
        settle()

        val held = assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop")) }

        assertThat(held).contains("That took 60")
        assertThat(held).endsWith(
            "Before you finish, run this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        )
    }

    @Test
    fun `blocks turn end when planning times out, names the file and counts it as pending`() {
        sync()
        synced.main.resolve(SOURCE).writeText("$BEFORE// more\n")
        hook("PostToolUse", EDIT)
        settle()
        glance()
        val gate = CountDownLatch(1)
        marked.planning = gate

        val ended = runCatching { holding(hook("Stop", guidance = brief())) }
        gate.countDown()

        assertThat(ended.getOrThrow()).isEqualTo(
            "entangler: static analysis of $SOURCE is not finished, so what it finds is not known yet. Before you finish, run " +
                "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        )
        assertThat(events.file.readLines().last()).contains("\"pending\":1,")
        assertThat(events.file.readLines().last()).contains("\"blocked\":true")
    }

    @Test
    @Timeout(60)
    fun `after reporting pending planning once, Stop waits and reports again only when analysis starts`() {
        sync()
        marked.strict = false
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        glance()
        marked.strict = true
        val planning = CountDownLatch(1)
        marked.planning = planning
        val unfinished =
            "entangler: static analysis of $SOURCE is not finished, so what it finds is not known yet. Before you finish, run " +
                "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"

        val ending = brief()
        val first = holding(hook("Stop", guidance = ending))
        val second = hook("Stop", guidance = ending)
        val passed = parseObject(events.file.readLines().last())!!.int("unfinished")
        val gate = CountDownLatch(1)
        marked.gate = gate
        planning.countDown()
        marked.waiting.acquire()
        ending.settle()
        val third = holding(hook("Stop", guidance = ending))
        val entries = events.file.readLines().takeLast(3).joinToString("\n")
        val fourth = hook("Stop", guidance = ending)
        gate.countDown()
        settle()

        assertThat(first).isEqualTo(unfinished)
        assertThat(second).isEqualTo(NOTHING)
        assertThat(passed).isEqualTo(1)
        assertWithMessage(entries).that(third).isEqualTo(unfinished)
        assertWithMessage(entries).that(fourth).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    @Timeout(60)
    fun `for unchanged files and analyses, Stop reports pending planning and pending analysis once each`() {
        sync()
        marked.strict = false
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        glance()
        marked.strict = true
        val gate = CountDownLatch(1)
        marked.gate = gate
        val planning = CountDownLatch(1)
        marked.planning = planning
        val ending = brief()
        val ends = mutableListOf(holding(hook("Stop", guidance = ending)))
        planning.countDown()
        marked.planning = null
        marked.waiting.acquire()
        ending.settle()
        ends += holding(hook("Stop", guidance = ending))
        repeat(2) {
            val again = CountDownLatch(1)
            marked.planning = again
            ends += holding(hook("Stop", guidance = ending))
            again.countDown()
            marked.planning = null
            ending.settle()
            ends += holding(hook("Stop", guidance = ending))
        }
        gate.countDown()
        settle()

        assertThat(ends.take(2).map { it?.contains("static analysis of $SOURCE is not finished") }).containsExactly(true, true)
        assertThat(ends.drop(2)).containsExactly(null, null, null, null)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `a known finding blocks turn end immediately and the reply names the file still under analysis`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)
        marked.waiting.acquire()

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop")) } }
        gate.countDown()

        assertThat(held.getOrThrow()).isEqualTo(
            naming(SOURCE, asserted(3)) +
                "entangler: static analysis of $OTHER is not finished, so what it finds is not known yet. Before you finish, run " +
                "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $OTHER\n"
        )
    }

    @Test
    fun `reads a shared fact once per turn end across all files in the session`() {
        sync()
        hook("SessionStart")
        val files = (1..30).map { "app/src/File$it.kt" }
        files.forEach { synced.main.resolve(it).writeText(CLEAN) }
        hook("PostToolUse", SHELL)
        looked()
        marked.plans.clear()
        marked.reads.set(0)

        val first = hook("Stop")
        settle()
        val once = marked.reads.get()
        val planned = marked.plans.map { it.first }.distinct()
        val second = hook("Stop")
        settle()

        assertThat(listOf(first, second)).containsExactly(NOTHING, NOTHING)
        assertThat(planned).containsExactlyElementsIn(files.map { synced.main.resolve(it) })
        assertThat(once).isEqualTo(1)
        assertThat(marked.reads.get()).isEqualTo(2)
        assertThat(events.file.readLines().last()).contains("\"unread\":0,\"replanned\":30,")
    }

    @Test
    fun `names the checkout and leaves its session files untouched when wiring times out at turn end`() {
        sync()
        hook("SessionStart")
        val there = linked().root
        there.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"${there.resolve(SOURCE)}","old_string":"a","new_string":"b"}""")
        settle()
        hook("PostToolUse", shell("git -C $there status"))
        looked()
        val gate = CountDownLatch(1)
        val looking = CountDownLatch(1)
        logic.covering = {
            if (there in it) {
                looking.countDown()
                gate.await()
            }
        }
        val changed = CompletableFuture.runAsync { logic.changed(there) }
        looking.await()

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop", guidance = brief())) } }
        gate.countDown()
        changed.join()

        assertThat(held.getOrThrow()).isEqualTo(unread(there))
        assertThat(holding(hook("Stop"))).isEqualTo(naming(there.resolve(SOURCE).toString(), asserted(3)))
    }

    @Test
    fun `reports unfinished analysis at turn end, skips the next wait and reports it again after an edit`() {
        sync()
        val unfinished = { file: String ->
            "entangler: static analysis of $file is not finished, so what it finds is not known yet. Before you finish, run " +
                "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $file\n"
        }
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(SOURCE).writeText("$BEFORE// more\n")
        hook("PostToolUse", EDIT)
        marked.waiting.acquire()
        peek()

        val first = holding(hook("Stop", guidance = brief()))
        val second = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { hook("Stop") } }
        val passed = events.file.readLines().last()
        synced.main.resolve(SOURCE).writeText("$BEFORE// more still\n")
        hook("PostToolUse", EDIT)
        val third = holding(hook("Stop", guidance = brief()))
        gate.countDown()

        assertThat(first).isEqualTo(unfinished(SOURCE))
        assertThat(second.getOrThrow()).isEqualTo(NOTHING)
        assertThat(passed).contains("\"blocked\":false")
        assertThat(passed).contains("\"unfinished\":1,")
        assertThat(third).isEqualTo(unfinished(SOURCE))
    }

    @Test
    fun `waits again for a replanned unfinished file and blocks turn end on its findings`() {
        sync()
        marked.strict = false
        val first = CountDownLatch(1)
        marked.gate = first
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        marked.waiting.acquire()
        val named = holding(hook("Stop", guidance = brief()))
        first.countDown()
        settle()
        marked.waiting.drainPermits()
        val second = CountDownLatch(1)
        marked.gate = second
        marked.strict = true

        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.waiting.acquire()
        second.countDown()

        assertThat(named).contains("static analysis of $SOURCE is not finished")
        assertThat(holding(ended.join())).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `reports each unanalyzed file with its own analyzer's reason at turn end`() {
        sync()
        synced.main.resolve(SOURCE).writeText("class A { unparsed }\n")
        hook("PostToolUse", EDIT)
        synced.main.resolve(OTHER).writeText(UNCOMPILED)
        hook("PostToolUse", CALLER_EDIT)
        settle()

        val held = holding(hook("Stop"))

        assertThat(held).contains("static analysis could not be completed here for $SOURCE: could not parse it.")
        assertThat(held).contains("static analysis could not be completed here for $OTHER. When")
    }

    @Test
    fun `the Stop hook blocks once for a skipped analyzer and lists the reason and build tasks`() {
        sync()
        marked.able = false
        marked.builders = listOf(":app:compileDebugKotlin")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        val first = holding(hook("Stop"))
        val recorded = events.file.readLines().last()
        val second = hook("Stop")

        assertThat(first).isEqualTo(
            "entangler: static analysis did not run here on $SOURCE: nothing is built yet. What the analyzers would find is not " +
                "known. This Gradle task builds what they lack: :app:compileDebugKotlin. These Gradle tasks check it: detekt.\n"
        )
        assertThat(parseObject(recorded)!!.int("unanalyzed")).isEqualTo(1)
        assertThat(recorded).contains(""""hold":["unanalyzed"],"analyses"""")
        assertThat(second).isEqualTo(NOTHING)
    }

    @Test
    fun `blocks turn end again when a reverted edit that prevented analysis is reapplied`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        val first = holding(hook("Stop"))
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        settle()
        val back = hook("Stop")
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()

        val again = holding(hook("Stop"))

        assertThat(first).startsWith("entangler: static analysis could not be completed here for $SOURCE")
        assertThat(back).isEqualTo(NOTHING)
        assertThat(again).isEqualTo(first)
    }

    @Test
    fun `repeated analyzer failures block turn end only once while the file stays unchanged`() {
        sync()
        marked.failing = true
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        val ends = (1..3).map { holding(hook("Stop")) }

        assertThat(ends.first()).startsWith("entangler: static analysis could not be completed here for $SOURCE: the tool could not run.")
        assertThat(ends.drop(1)).containsExactly(null, null)
    }

    @Test
    fun `drops a file from the session when its contents match the original`() {
        sync()
        hook("PreToolUse", EDIT)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        marked.plans.clear()
        synced.main.resolve(SOURCE).writeText(BEFORE)

        val restored = hook("Stop")
        settle()
        val planned = marked.plans.toList()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        val changed = holding(hook("Stop"))

        assertThat(restored).isEqualTo(NOTHING)
        assertThat(changed).isEqualTo(naming(SOURCE, asserted(3)))
        assertThat(planned).isEmpty()
    }

    @Test
    fun `logs step durations and file count at turn end`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        hook("Stop")

        val steps = Regex(""""steps":\{"scans":\d+,"wiring":\d+,"planning":\d+,"sync":\d+,"gather":\d+,"files":1}""")
        assertThat(steps.containsMatchIn(events.file.readLines().last())).isTrue()
    }

    @Test
    fun `logs which kinds of lines blocked the turn from ending`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop")
        val findings = events.file.readLines().last()
        marked.failing = true
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", EDIT)
        settle()

        hook("Stop")

        assertThat(findings).contains(""""heard":true,"held":false,"hold":["findings"],"analyses"""")
        assertThat(events.file.readLines().last()).contains(""""heard":true,"held":false,"hold":["unanalyzed"],"analyses"""")
    }

    @Test
    fun `the second Stop logs the previous block and what it defers to the next reply`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        hook("Stop", ENDING_AGAIN)

        assertThat(events.file.readLines().last()).contains(""""heard":true,"held":true,"carried":["findings"],"analyses"""")
    }

    @Test
    fun `logs the message types in each reply`() {
        sync()
        hook("SessionStart")
        val started = events.file.readLines().last()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        hook("PostToolUse", SEARCH)

        val told = events.file.readLines().takeLast(2).filter { """"told":[]""" !in it }
        assertThat(started).contains(""""heard":true,"notices":["standing"],"analyses"""")
        assertThat(told.single()).contains(""""heard":true,"notices":["findings"],"analyses"""")
    }

    @Test
    fun `logs a reply as unheard when the event was handled too late`() {
        sync()
        val late =
            Guidance(
                SPANS,
                Worktrees(SPANS, Unwatched, USER_HOME),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                settings,
                stats,
                home.launcher,
                Duration.ofSeconds(4),
                clock,
                {
                    ahead += Duration.ofSeconds(5)
                    stamps.instant()
                },
                read,
                steady,
                ticks,
                failed,
            )
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT, guidance = late)
        settle()

        val reply = hook("Stop", guidance = late)

        assertThat(reply).isEqualTo(NOTHING)
        assertThat(events.file.readLines().last()).contains(""""heard":false,"held":false,"analyses"""")
    }

    @Test
    fun `sends no guidance and records nothing when the mode is off`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        settings.mode("off")

        assertThat(hook("PostToolUse", EDIT)).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(events.file.exists()).isFalse()
    }

    @Test
    @Timeout(60)
    fun `turn end blocks on findings introduced while waiting for the file's plan`() {
        sync()
        synced.main.resolve(OTHER).writeText(CLEAN)
        hook("PostToolUse", CALLER_EDIT)
        settle()
        val gate = CountDownLatch(1)
        marked.planning = gate
        val ended = CompletableFuture.supplyAsync { holding(hook("Stop")) }
        marked.held.acquire()
        synced.main.resolve(OTHER).writeText(MARKED)
        marked.planning = null
        gate.countDown()

        assertThat(ended.join()).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    @Timeout(60)
    fun `turn end ignores findings removed while waiting for the file's plan`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)
        settle()
        val gate = CountDownLatch(1)
        marked.planning = gate
        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.held.acquire()
        synced.main.resolve(OTHER).writeText(CLEAN)
        marked.planning = null
        gate.countDown()

        assertThat(ended.join()).isEqualTo(NOTHING)
        assertThat(guidance.left("s")).isEmpty()
    }

    @Test
    @Timeout(60)
    fun `turn end reports a file rewritten during planning as unfinished if the wait times out`() {
        sync()
        synced.main.resolve(OTHER).writeText(CLEAN)
        hook("PostToolUse", CALLER_EDIT)
        settle()
        val gate = CountDownLatch(1)
        marked.planning = gate
        val ended = CompletableFuture.supplyAsync { holding(hook("Stop")) }
        marked.held.acquire()
        synced.main.resolve(OTHER).writeText(MARKED)
        ahead = Duration.ofMinutes(3)
        marked.planning = null
        gate.countDown()

        assertThat(ended.join()).isEqualTo(
            "entangler: static analysis of $OTHER is not finished, so what it finds is not known yet. Before you finish, run " +
                "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $OTHER\n"
        )
    }

    @Test
    @Timeout(60)
    fun `clearing blocking findings makes turn end wait for the session's other files`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(OTHER).writeText(CLEAN)
        hook("PostToolUse", CALLER_EDIT)
        marked.waiting.acquire()
        guidance.settle()
        val planning = CountDownLatch(1)
        marked.planning = planning
        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.held.acquire()
        synced.main.resolve(SOURCE).writeText("$BEFORE// more\n")
        marked.planning = null
        planning.countDown()
        marked.waiting.acquire()
        marked.gate = null
        gate.countDown()

        assertThat(ended.join()).isEqualTo(NOTHING)
    }

    @Test
    @Timeout(60)
    fun `planned throws if turn end plans no files`() {
        sync()
        hook("SessionStart")

        val failure = assertThrows<IllegalStateException> { planned(brief()) }

        assertThat(failure).hasMessageThat().contains("planned no file")
    }
}
